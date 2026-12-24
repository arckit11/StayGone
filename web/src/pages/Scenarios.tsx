import { useState, type FormEvent } from "react";
import { post, put, remove, type AppRecord, type Run, type Scenario, type Schedule, type Workspace } from "../api";
import { choosePlace, isConnected, offered, places } from "../environments";
import { useAction, useResource } from "../hooks";
import { MODES, SCENARIOS } from "../scenarios";
import { Head, hour, plural, Problem, when } from "../ui";

const GUARDS = ["ledger-filter", "write-then-check", "key-destroy", "second-sweep", "cancel-queued", "restore-gate",
  "hold-recheck"];

export function Scenarios({ workspace, environment: wanted }: { workspace: Workspace; environment?: string }) {
  const base = `/api/workspaces/${workspace.id}`;
  const apps = useResource<AppRecord[]>(`${base}/apps`, 3000);
  const scenarios = useResource<Scenario[]>("/api/scenarios");
  const schedules = useResource<Schedule[]>(`${base}/schedules`);
  const tests = places(apps.data ?? []).filter((p) => p.environment.kind === "test");
  const place = choosePlace(tests, wanted);
  const id = place?.environment.id;
  const runs = useResource<Run[]>(id ? `${base}/runs?environment=${id}` : "", 5000);
  const start = useAction();
  const nightly = useAction();
  const [mode, setMode] = useState("normal");
  const [picked, setPicked] = useState<number[]>();
  const [repeats, setRepeats] = useState(1);
  const [users, setUsers] = useState<number>();
  const [deletes, setDeletes] = useState<number>();
  const [seed, setSeed] = useState(1);
  const [guards, setGuards] = useState<string[]>([]);
  const [at, setAt] = useState("02:00");
  const mayEdit = workspace.role !== "AUDITOR";

  if (!apps.data) {
    return apps.error ? <Problem message={apps.error} /> : <p className="loading">Loading…</p>;
  }
  if (!place) {
    return (
      <Head title="Choose how to break the deletion">
        There is no test environment yet. <a href="#/setup">Add one</a> first. Production is never broken.
      </Head>
    );
  }

  const environment = place.environment;
  const connected = isConnected(environment);
  const can = offered(environment);
  const choices =
    scenarios.data?.filter((s) => (can.size ? can.has(s.number) : s.number <= 100) && connected === s.number > 100) ??
    [];
  const chosen = choices.map((s) => s.number).filter((n) => (picked ?? [choices[0]?.number]).includes(n));
  const count = users ?? (connected ? 50 : 500);
  const erase = deletes ?? (connected ? 10 : 50);
  const online = environment.runners.some((r) => r.online);
  const total = chosen.length * repeats;
  const timed = runs.data?.flatMap((r) => (r.result?.seconds ? [r.result.seconds] : [])) ?? [];
  const minutes = timed.length ? (total * timed.reduce((a, b) => a + b, 0)) / timed.length / 60 : undefined;
  const schedule = schedules.data?.find((s) => s.environmentId === id);
  const request = () => ({
    mode: connected ? "connected" : mode,
    users: count,
    deletes: erase,
  });

  function toggle(number: number) {
    setPicked(chosen.includes(number) ? chosen.filter((n) => n !== number) : [...chosen, number]);
  }

  function queue(event: FormEvent) {
    event.preventDefault();
    void start.run(async () => {
      let first: string | undefined;
      for (let repeat = 0; repeat < repeats; repeat++) {
        for (const scenario of chosen) {
          const made = await post<{ id: string }>(`${base}/runs`, {
            environmentId: id,
            scenario,
            seed: seed + repeat,
            disabledGuards: !connected && mode === "guarded" ? guards.join(",") : "",
            ...request(),
          });
          first ??= made.id;
        }
      }
      window.location.hash = `#/live/${first}`;
    });
  }

  function save() {
    void nightly.run(async () => {
      // The time is chosen on this clock and kept in UTC.
      const [h, m] = at.split(":").map(Number);
      const time = new Date();
      time.setHours(h, m, 0, 0);
      await put(`${base}/environments/${id}/schedule`, {
        scenarios: chosen,
        at: time.toISOString().slice(11, 16),
        ...request(),
      });
      await schedules.reload();
    });
  }

  return (
    <>
      <Head
        title="Choose how to break the deletion"
        actions={
          tests.length > 1 && (
            <select
              aria-label="Environment"
              value={id}
              onChange={(e) => (window.location.hash = `#/scenarios/${e.target.value}`)}
            >
              {tests.map((p) => (
                <option key={p.environment.id} value={p.environment.id}>
                  {p.app} / {p.environment.name}
                </option>
              ))}
            </select>
          )
        }
      >
        Each scenario deletes fake users while something goes wrong, then looks for them in every store. This is{" "}
        {place.app}, {environment.name}.
      </Head>

      <form className="choose" onSubmit={queue}>
        <div className="scenario-list">
          {choices.map((s) => (
            <label key={s.number} className={chosen.includes(s.number) ? "scenario on" : "scenario"}>
              <input
                type="checkbox"
                name="scenario"
                value={s.number}
                checked={chosen.includes(s.number)}
                onChange={() => toggle(s.number)}
              />
              <span>
                <strong>{SCENARIOS[s.number]?.name ?? s.title}</strong>
                <small>{SCENARIOS[s.number]?.detail ?? s.title}</small>
              </span>
              <em>{s.rule}</em>
            </label>
          ))}
        </div>

        <div className="panel stack">
          <h3>This run</h3>
          <div className="count">
            <span className="big zero">{chosen.length}</span> of {plural(choices.length, "scenario")}
          </div>
          {connected ? (
            <p>
              <strong>Your app’s own deletion</strong> is tested, through its own API.
            </p>
          ) : (
            <fieldset className="modes">
              <legend>Deletion to test</legend>
              {["normal", "retrying", "guarded"].map((m) => (
                <label key={m}>
                  <input type="radio" name="mode" value={m} checked={mode === m} onChange={() => setMode(m)} />
                  <strong>{MODES[m][0]}</strong>, {MODES[m][1]}
                </label>
              ))}
            </fieldset>
          )}
          <label>
            Repeat with different seeds
            <select name="repeats" value={repeats} onChange={(e) => setRepeats(Number(e.target.value))}>
              {[1, 3, 5, 10, 20].map((n) => (
                <option key={n} value={n}>
                  {n === 1 ? "Once" : `${n} times`}
                </option>
              ))}
            </select>
          </label>
          <details>
            <summary>Users, seed and guards</summary>
            <div className="stack" style={{ marginTop: "0.6rem" }}>
              <label>
                Fake users
                <input name="users" type="number" min={1} max={5000} value={count} onChange={(e) => setUsers(Number(e.target.value))} />
              </label>
              <label>
                To delete
                <input name="deletes" type="number" min={1} max={count} value={erase} onChange={(e) => setDeletes(Number(e.target.value))} />
              </label>
              <label>
                First seed
                <input name="seed" type="number" value={seed} onChange={(e) => setSeed(Number(e.target.value))} />
              </label>
              {!connected && mode === "guarded" && (
                <div>
                  <strong>Switch off a guard, to check the runner notices</strong>
                  {GUARDS.map((g) => (
                    <label key={g} style={{ flexDirection: "row", gap: "0.5rem", fontWeight: 400 }}>
                      <input
                        type="checkbox"
                        checked={guards.includes(g)}
                        onChange={(e) =>
                          setGuards(e.target.checked ? [...guards, g] : guards.filter((x) => x !== g))
                        }
                      />
                      {g}
                    </label>
                  ))}
                </div>
              )}
            </div>
          </details>
          <div>
            {plural(total, "run")}.{" "}
            {minutes === undefined
              ? "The first run will show how long one takes."
              : `About ${plural(Math.max(1, Math.round(minutes)), "minute")} on this runner.`}
            {!online && " No runner is online, so they wait in the queue."}
          </div>
          <Problem message={start.error} />
          {mayEdit && (
            <button className="wide" disabled={start.busy || chosen.length === 0}>
              Start run
            </button>
          )}
          <p className="muted">
            {connected
              ? "Runs only on a test environment. The runner refuses stores that are not marked as one."
              : "A run erases all data in the test stores first. The runner refuses to break an environment without your test marker."}
          </p>

          {mayEdit && (
            <details>
              <summary>{schedule ? `Runs every day at ${hour(schedule.nextAt)}` : "Run these every day"}</summary>
              {schedule && (
                <p className="muted">
                  {plural(schedule.scenarios.length, "scenario")}, next {when(schedule.nextAt).toLowerCase()}.
                </p>
              )}
              <div className="row">
                <input type="time" aria-label="Time of day" value={at} onChange={(e) => setAt(e.target.value)} />
                <button type="button" className="quiet" disabled={nightly.busy || chosen.length === 0} onClick={save}>
                  Save daily run
                </button>
                {schedule && (
                  <button
                    type="button"
                    className="quiet"
                    onClick={() =>
                      nightly.run(async () => {
                        await remove(`${base}/environments/${id}/schedule`);
                        await schedules.reload();
                      })
                    }
                  >
                    Stop
                  </button>
                )}
              </div>
              <Problem message={nightly.error} />
            </details>
          )}
        </div>
      </form>
    </>
  );
}
