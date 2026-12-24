import { useEffect, useState } from "react";
import { post, type Run, type RunDetail, type RunEvent, type Workspace } from "../api";
import { useAction, useResource } from "../hooks";
import { modeName, scenarioName } from "../scenarios";
import { Lanes, Legend, stateAt, story } from "../timeline";
import { Head, plural, Problem, Result, when } from "../ui";

/** Follows the server's stream. The browser reconnects by itself and asks only for what it has not seen. */
function useLiveRun(path: string) {
  const [run, setRun] = useState<Run>();
  const [events, setEvents] = useState<RunEvent[]>([]);
  const [lost, setLost] = useState(false);

  useEffect(() => {
    if (!path) {
      return;
    }
    setRun(undefined);
    setEvents([]);
    const source = new EventSource(`${path}/stream`);
    const seen = new Set<number>();
    source.addEventListener("run-event", (message) => {
      const event: RunEvent = JSON.parse(message.data);
      if (!seen.has(event.id)) {
        seen.add(event.id);
        setEvents((all) => [...all, event]);
      }
    });
    source.addEventListener("state", (message) => setRun(JSON.parse(message.data)));
    source.addEventListener("end", () => source.close());
    source.onopen = () => setLost(false);
    source.onerror = () => setLost(source.readyState !== EventSource.CLOSED);
    return () => source.close();
  }, [path]);

  return { run, events, lost };
}

/** The faults switched on and not yet off, in the latest attempt. */
function activeFaults(events: RunEvent[], attempt: number) {
  const active = new Map<string, string>();
  for (const event of events.filter((e) => e.attempt === attempt)) {
    if (event.type === "FAULT_ON") {
      active.set(event.store ?? "", event.message);
    } else if (event.type === "FAULT_OFF") {
      if (event.store) active.delete(event.store);
      else active.clear();
    }
  }
  return [...active.values()];
}

const TITLES: Record<Run["state"], string> = {
  QUEUED: "Waiting for a runner",
  RUNNING: "Deleting while something goes wrong",
  PASSED: "Deleted users stayed gone",
  BROKEN: "Deleted users came back",
  INVALID: "This run proves nothing",
  CANCELLED: "Run cancelled",
  ABANDONED: "The runner gave up on this run",
};

export function Live({ workspace, id }: { workspace: Workspace; id?: string }) {
  const base = `/api/workspaces/${workspace.id}`;
  const runs = useResource<Run[]>(`${base}/runs`, 5000);
  // Which run to show is settled once, so that the page does not jump while someone reads it.
  const [followed, setFollowed] = useState(id);
  const latest = runs.data?.find((r) => r.state === "RUNNING") ?? runs.data?.find((r) => r.state !== "QUEUED") ?? runs.data?.[0];
  useEffect(() => {
    if (!followed && latest) setFollowed(latest.id);
  }, [followed, latest]);

  const path = followed ? `${base}/runs/${followed}` : "";
  const { run, events, lost } = useLiveRun(path);
  // Findings arrive with the result, so ask again when the state changes.
  const detail = useResource<RunDetail>(path ? `${path}?state=${run?.state ?? ""}` : "");
  const cancel = useAction();
  const report = useAction();
  const [at, setAt] = useState<number>();
  const [playing, setPlaying] = useState(false);

  const drawn = run && story(run, events);
  const length = drawn?.length ?? 0;
  const unfinished = run?.state === "QUEUED" || run?.state === "RUNNING";
  const cursor = unfinished ? length : Math.min(at ?? length, length);

  useEffect(() => {
    if (!playing || !length) return;
    // The whole run plays in about eight seconds, however long it took.
    const timer = setInterval(() => setAt((t) => Math.min(length, (t ?? 0) + length / 160)), 50);
    return () => clearInterval(timer);
  }, [playing, length]);
  useEffect(() => {
    if (playing && at !== undefined && at >= length) setPlaying(false);
  }, [playing, at, length]);

  if (!followed) {
    return runs.data && runs.data.length === 0 ? (
      <Head title="No runs yet" actions={<a className="button" href="#/scenarios">Choose scenarios</a>}>
        Start a run to watch it here as it happens.
      </Head>
    ) : (
      <Problem message={runs.error} />
    );
  }
  if (!run) {
    return detail.error ? <Problem message={detail.error} /> : <p className="loading">Loading…</p>;
  }
  const result = run.result;
  const findings = detail.data?.findings ?? [];
  const faults = run.state === "RUNNING" ? activeFaults(events, run.attempt) : [];
  const title = run.state === "BROKEN" && !result?.cameBack ? "A deletion rule was broken" : TITLES[run.state];

  return (
    <>
      <Head
        title={title}
        actions={
          <>
            {findings.length > 0 && (
              <a className="button" href={`#/failures/${run.id}`}>
                See the cause
              </a>
            )}
            <a className="button quiet" href={`#/scenarios/${run.environmentId}`}>
              Change scenarios
            </a>
            {unfinished && workspace.role !== "AUDITOR" && (
              <button className="quiet" disabled={cancel.busy} onClick={() => cancel.run(() => post(`${path}/cancel`))}>
                Cancel run
              </button>
            )}
          </>
        }
      >
        {detail.data?.app}, run {run.number}. {scenarioName(run.scenario)}, {modeName(run.mode).toLowerCase()} deletion,
        seed {run.seed}, {run.deletes} of {run.users} fake users deleted.
        {run.disabledGuards && ` Guards switched off: ${run.disabledGuards}.`}
      </Head>

      <Problem message={cancel.error ?? report.error} />
      {lost && <p className="note">The live connection dropped; reconnecting…</p>}
      {faults.length > 0 && (
        <p className="note bad" role="status">
          Fault active: {faults.join("; ")}
        </p>
      )}
      {run.state === "INVALID" && (
        <p className="note">This run proves nothing either way, and is not a pass. {result?.invalidReason}</p>
      )}

      {!drawn ? (
        <p className="muted">
          {events.length ? events.at(-1)!.message : "The store-by-store picture appears at the first reading."}
        </p>
      ) : (
        <>
          {!unfinished && (
            <div className="scrub">
              <button
                onClick={() => {
                  if (!playing && cursor >= length) setAt(0);
                  setPlaying(!playing);
                }}
              >
                {playing ? "Pause" : "Play run"}
              </button>
              <output>
                {cursor.toFixed(1)} of {length.toFixed(0)} s
              </output>
              <input
                type="range"
                aria-label="Moment of the run"
                min={0}
                max={length}
                step={0.1}
                value={cursor}
                onChange={(e) => {
                  setPlaying(false);
                  setAt(Number(e.target.value));
                }}
              />
            </div>
          )}
          <Lanes story={drawn} cursor={cursor} />
          <Legend />

          <div className="split">
            <div>
              <h2>Right now</h2>
              <table className="plain right-now">
                <tbody>
                  {stateAt(drawn, cursor).map(({ store, segment }) => (
                    <tr key={store}>
                      <td>{store}</td>
                      <td style={{ textAlign: "right" }} className={segment.kind === "back" ? "bad" : ""}>
                        {segment.kind === "gone"
                          ? "Gone"
                          : segment.kind === "back"
                            ? segment.label.startsWith("Back")
                              ? "Came back"
                              : "Still there"
                            : segment.kind === "kept"
                              ? "Kept"
                              : "Present"}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <div>
              <h2>What happened</h2>
              <table className="plain happened">
                <tbody>
                  {drawn.happened
                    .filter((m) => m.at <= cursor)
                    .map((m, i) => (
                      <tr key={`${m.at}-${i}`} className={m.bad ? "bad" : ""}>
                        <td>{m.at.toFixed(1)} s</td>
                        <td>{m.text}</td>
                      </tr>
                    ))}
                </tbody>
              </table>
            </div>
          </div>
          <p className="muted">
            Times are when the runner first saw each change in a store, not the instant it was made.
          </p>
        </>
      )}

      {result && (run.state === "PASSED" || run.state === "BROKEN") && (
        <>
          <h2>Result</h2>
          <table className="plain result">
            <tbody>
              {(
                [
                  ["Came back to a live store", result.cameBack, true],
                  ["Left behind, never complete", result.leftBehind, true],
                  ["Still readable in Kafka", drawn?.rows.some((r) => r.store === "Kafka") ? result.keptInLog : undefined, false],
                  ["Kept in the backup", result.keptInBackup, false],
                  ["Kept under a legal hold", result.held || undefined, false],
                  ["Lost data despite the hold", result.held ? result.heldAndLost : undefined, true],
                ] as const
              ).map(
                ([name, value, bad]) =>
                  value !== undefined && (
                    <tr key={name}>
                      <td>{name}</td>
                      <td className={bad && value ? "bad" : ""}>{plural(value, "user")}</td>
                    </tr>
                  ),
              )}
            </tbody>
          </table>
          {findings.length === 0 && <p>No rule was broken.</p>}
        </>
      )}

      <p style={{ marginTop: "1.6rem" }}>
        {["PASSED", "BROKEN", "INVALID"].includes(run.state) && workspace.role !== "AUDITOR" && (
          <button
            className="quiet report"
            disabled={report.busy}
            onClick={() =>
              report.run(async () => {
                const made = await post<{ id: string }>(`${path}/report`);
                window.location.hash = `#/reports/${made.id}`;
              })
            }
          >
            Make a signed report
          </button>
        )}
      </p>

      {!!runs.data?.length && (
        <>
          <h2>All runs</h2>
          <div className="scroll">
            <table className="runs">
              <thead>
                <tr>
                  <th>Run</th>
                  <th>Scenario</th>
                  <th>Deletion</th>
                  <th>Result</th>
                  <th>Queued</th>
                </tr>
              </thead>
              <tbody>
                {/* The run being followed is newer here than in the list, which is asked for now and then. */}
                {runs.data.slice(0, 15).map((each) => (each.id === run.id ? run : each)).map((r) => (
                  <tr key={r.id}>
                    <td>
                      <a href={`#/live/${r.id}`}>Run {r.number}</a>
                    </td>
                    <td>{scenarioName(r.scenario)}</td>
                    <td>{modeName(r.mode)}</td>
                    <td>
                      <Result state={r.state} cameBack={r.result?.cameBack} />
                    </td>
                    <td>{when(r.createdAt)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </>
      )}
    </>
  );
}
