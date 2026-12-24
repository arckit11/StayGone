import type { RunEvent, Run } from "./api";
import { SCENARIOS } from "./scenarios";
import { storeName } from "./ui";

export type Kind = "present" | "gone" | "back" | "kept";

export interface Segment {
  from: number;
  to: number;
  kind: Kind;
  label: string;
}

export interface Moment {
  at: number;
  text: string;
  bad: boolean;
}

export interface Story {
  length: number;
  marks: { at: number; text: string }[];
  rows: { store: string; segments: Segment[] }[];
  happened: Moment[];
  deletedAt?: number;
  faultAt?: number;
}

/** The event at which each scenario's fault takes effect, which is not always where it was set up. */
function momentOf(scenario: number, events: RunEvent[]) {
  const felt = events.findIndex((e) => e.type === "FAULT_FELT");
  const action = (words: string) => events.find((e) => e.type === "ACTION" && e.message.includes(words));
  const exact =
    scenario === 1 || scenario === 2
      ? // The old events are queued while the indexer is down, and delivered when it is back.
        felt < 0 ? undefined : events.slice(felt + 1).find((e) => e.type === "FAULT_OFF")
      : scenario === 5 || scenario === 6 || scenario === 102
        ? events.find((e) => e.type === "FAULT_ON")
        : scenario === 7
          ? action("tried again")
          : scenario === 8 || scenario === 103
            ? events.find((e) => e.type === "FAULT_OFF" && e.store === "postgres")
            : scenario === 9
              ? action("the copy wrote")
              : scenario === 10
                ? action("legal hold is accepted")
                : undefined;
  return exact ?? events[felt];
}

/** The order the stores are listed in: those serving the app first, then those that only keep. */
const ORDER = ["postgres", "qdrant", "redis"];
const rank = (store: string) => (store === "kafka" ? 100 : ORDER.includes(store) ? ORDER.indexOf(store) : 50);

/**
 * The store-by-store account of a run's latest attempt, made only from what the runner recorded. A store's state is
 * what the runner read there, so a change is placed where it was first seen, not where it was made.
 */
export function story(run: Run, events: RunEvent[]): Story | undefined {
  const own = events.filter((e) => e.attempt === run.attempt);
  const looks = own.filter((e) => e.type === "OBSERVATION" && e.data);
  if (looks.length === 0) {
    return undefined;
  }
  // The clock starts when every probe had found every user, just before anything was deleted.
  const start = Date.parse((own.find((e) => e.message.startsWith("baseline:")) ?? own[0]).at);
  const seconds = (event: RunEvent) => Math.max(0, (Date.parse(event.at) - start) / 1000);
  const length = Math.max(1, seconds(own.at(-1)!));
  const happened: Moment[] = [];

  const reported = looks.find((l) => l.data!.deleted > 0 && l.data!.complete >= l.data!.deleted);
  const deletedAt = reported && seconds(reported);
  if (deletedAt !== undefined) {
    happened.push({ at: deletedAt, text: "The app reported every deletion complete", bad: false });
  }
  const words = SCENARIOS[run.scenario];
  const fault = momentOf(run.scenario, own);
  const faultAt = fault && seconds(fault);
  for (const event of own) {
    if (event.type === "FAULT_ON" || event.type === "FAULT_FELT") {
      const text = event.message.replace(/^fault felt: /, "");
      happened.push({ at: seconds(event), text: text[0].toUpperCase() + text.slice(1), bad: false });
    }
  }

  const stores = [...new Set(looks.flatMap((look) => Object.keys(look.data!.found)))].sort(
    (a, b) => rank(a) - rank(b) || a.localeCompare(b),
  );
  const rows = stores.map((store) => {
    const retained = store === "kafka";
    const segments: Segment[] = [];
    let wasGone = false;
    let kind: Kind = retained ? "kept" : "present";
    let label = retained ? "Still in the log" : "";
    let from = 0;
    for (const look of looks) {
      const at = seconds(look);
      const count = look.data!.found[store] ?? 0;
      let next: Kind;
      if (count === 0) {
        next = "gone";
      } else if (retained) {
        next = "kept";
      } else if (wasGone || (deletedAt !== undefined && at >= deletedAt)) {
        next = "back";
      } else {
        next = "present";
      }
      if (next === kind) {
        continue;
      }
      segments.push({ from, to: at, kind, label });
      const returned = next === "back" && wasGone;
      label =
        next === "gone"
          ? "Gone"
          : next === "back"
            ? returned
              ? `Back at ${at.toFixed(1)} s`
              : "Still there"
            : next === "kept"
              ? "In the log"
              : "";
      if (next === "gone") {
        happened.push({ at, text: `Nothing of the deleted users found in ${storeName(store)}`, bad: false });
        wasGone = true;
      } else if (next === "back") {
        const users = `${count} deleted ${count === 1 ? "user" : "users"}`;
        happened.push({
          at,
          text: returned ? `${storeName(store)} holds ${users} again` : `${storeName(store)} still holds ${users}`,
          bad: true,
        });
      }
      kind = next;
      from = at;
    }
    segments.push({ from, to: length, kind, label });
    return { store: storeName(store), segments };
  });
  if (run.result?.keptInBackup) {
    rows.push({
      store: "Backup",
      segments: [{ from: 0, to: length, kind: "kept", label: "Kept in the backup" }],
    });
  }

  const marks = [
    ...(deletedAt === undefined ? [] : [{ at: deletedAt, text: "Reported deleted" }]),
    ...(faultAt === undefined || !words ? [] : [{ at: faultAt, text: words.moment }]),
  ].sort((a, b) => a.at - b.at);
  happened.sort((a, b) => b.at - a.at);
  return { length, marks, rows, happened, deletedAt, faultAt };
}

/** What each store looked like at one moment. */
export function stateAt(story: Story, at: number) {
  return story.rows.map((row) => {
    const segment = row.segments.findLast((s) => s.from <= at && s.to > s.from) ?? row.segments[0];
    return { store: row.store, segment };
  });
}

export function Lanes({ story, cursor }: { story: Story; cursor?: number }) {
  const { length } = story;
  const percent = (seconds: number) => `${(100 * Math.min(seconds, length)) / length}%`;
  const shown = cursor ?? length;
  const step = [1, 2, 5, 10, 15, 30, 60, 120, 300, 600, 1800].find((s) => length / s <= 5) ?? 3600;
  const ticks = [...Array(Math.ceil(length / step)).keys()].map((i) => i * step).filter((t) => length - t > step * 0.4);

  return (
    <div className="lanes">
      <div className="lanes-inner">
        <div className="marks">
          {story.marks.map((mark, i) => {
            // A label near the right edge is put to the left of its line; close neighbours are set lower.
            const left = mark.at / length > 0.75;
            const low = i > 0 && (mark.at - story.marks[i - 1].at) / length < 0.22;
            return (
              <div
                key={mark.text}
                className={`mark${left ? " left" : ""}${low ? " low" : ""}`}
                style={left ? { right: `${100 - (100 * mark.at) / length}%` } : { left: percent(mark.at) }}
              >
                {mark.text}, {mark.at.toFixed(1)} s
              </div>
            );
          })}
        </div>
        {story.rows.map((row) => (
          <div className="lane" key={row.store}>
            <b>{row.store}</b>
            <div className="track">
              {row.segments
                .filter((s) => s.from < shown && s.to > s.from)
                .map((s) => (
                  <div
                    key={s.from}
                    className={`seg seg-${s.kind}`}
                    style={{ left: percent(s.from), width: `calc(${percent(Math.min(s.to, shown) - s.from)})` }}
                    title={`${row.store}: ${s.label || "data present"}, from ${s.from.toFixed(1)} s`}
                  >
                    {s.label && <span>{s.label}</span>}
                  </div>
                ))}
              {cursor !== undefined && <div className="cursor" style={{ left: percent(cursor) }} />}
            </div>
          </div>
        ))}
        <div className="axis" aria-hidden="true">
          {[...ticks, length].map((t, i) => (
            <span key={t} style={{ left: percent(t) }}>
              {i === ticks.length ? `${Math.round(t)} s` : i === 0 ? "0 s" : t}
            </span>
          ))}
        </div>
      </div>
    </div>
  );
}

export function Legend() {
  return (
    <div className="legend">
      <span>
        <i className="seg-present" />
        User’s data present
      </span>
      <span>
        <i style={{ border: "1px dashed var(--edge)" }} />
        Gone
      </span>
      <span>
        <i className="seg-back" />
        Came back or left behind
      </span>
      <span>
        <i className="seg-kept" />
        Kept, and declared
      </span>
    </div>
  );
}
