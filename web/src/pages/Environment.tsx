import { useState, type FormEvent } from "react";
import { post, type AppRecord, type Run, type Scenario, type Workspace } from "../api";
import { useAction, useResource } from "../hooks";
import { Problem, State, time } from "../ui";
import { DataMap } from "./DataMap";
import { WatchList } from "./WatchList";

const GUARDS = [
  "ledger-filter",
  "write-then-check",
  "key-destroy",
  "second-sweep",
  "cancel-queued",
  "restore-gate",
  "hold-recheck",
];

export function Environment({ workspace, id }: { workspace: Workspace; id: string }) {
  const base = `/api/workspaces/${workspace.id}`;
  const apps = useResource<AppRecord[]>(`${base}/apps`, 3000);
  const runs = useResource<Run[]>(`${base}/runs?environment=${id}`, 3000);
  const scenarios = useResource<Scenario[]>("/api/scenarios");
  const runner = useAction();
  const start = useAction();
  const [token, setToken] = useState<string>();
  const [mode, setMode] = useState("guarded");
  const [picked, setPicked] = useState<number>();
  const mayEdit = workspace.role !== "AUDITOR";

  const app = apps.data?.find((a) => a.environments.some((e) => e.id === id));
  const environment = app?.environments.find((e) => e.id === id);
  if (!environment) {
    return apps.data ? <p>No such environment.</p> : <Problem message={apps.error} />;
  }
  const online = environment.runners.some((r) => r.online);
  // What can be run is what the runners offer: those online, or else those seen before.
  const seen = environment.runners.filter((r) => r.lastSeen);
  const offered = new Set((online ? seen.filter((r) => r.online) : seen).flatMap((r) => r.scenarios));
  const choices = scenarios.data?.filter((s) => (offered.size ? offered.has(s.number) : s.number <= 100)) ?? [];
  const chosen = choices.find((s) => s.number === picked)?.number ?? choices[0]?.number;
  const connected = (chosen ?? 0) > 100;
  const hasConnected = [...offered].some((n) => n > 100);

  function addRunner(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    void runner.run(async () => {
      const made = await post<{ registrationToken: string }>(
        `${base}/environments/${id}/runners`,
        Object.fromEntries(new FormData(form)),
      );
      setToken(made.registrationToken);
      form.reset();
      await apps.reload();
    });
  }

  function queue(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = new FormData(event.currentTarget);
    void start.run(async () => {
      const made = await post<{ id: string }>(`${base}/runs`, {
        environmentId: id,
        scenario: Number(form.get("scenario")),
        mode: connected ? "connected" : mode,
        users: Number(form.get("users")),
        deletes: Number(form.get("deletes")),
        seed: Number(form.get("seed")),
        disabledGuards: !connected && mode === "guarded" ? form.getAll("guard").join(",") : "",
      });
      window.location.hash = `#/runs/${made.id}`;
    });
  }

  return (
    <>
      <h1>
        {app!.name} / {environment.name} <span className="tag">{environment.kind}</span>
      </h1>

      <section className="card">
        <h2>Runners</h2>
        <p className="muted">
          A runner sits next to your stores and only calls out. Passwords and user IDs stay with it.
        </p>
        {environment.runners.length > 0 && (
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>Name</th>
                  <th>Status</th>
                  <th>Stores it reaches</th>
                </tr>
              </thead>
              <tbody>
                {environment.runners.map((r) => (
                  <tr key={r.id}>
                    <td>{r.name}</td>
                    <td>
                      {r.online ? (
                        <span className="online">online</span>
                      ) : !r.registered ? (
                        <span className="muted">waiting to register</span>
                      ) : (
                        <span className="muted">offline{r.lastSeen && `, last seen ${time(r.lastSeen)}`}</span>
                      )}
                    </td>
                    <td>{r.stores.join(", ") || <span className="muted">not reported yet</span>}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        {mayEdit && (
          <form className="row" onSubmit={addRunner}>
            <input name="name" aria-label="Runner name" placeholder="Runner name" required />
            <button className="quiet">Add runner</button>
          </form>
        )}
        <Problem message={runner.error} />
        {token && (
          <div className="notice">
            <p>Run this on the machine beside your stores. The token works once, for an hour, and is not shown again.</p>
            <pre data-testid="register-command">
              ./pod agent --server {window.location.origin} --register {token}
            </pre>
            <p>For an app of your own, add <code>--app pod.yaml</code>.</p>
          </div>
        )}
      </section>

      {environment.kind === "production" ? (
        <p className="notice">
          Faults are never injected into production. Production allows only watch mode, which reads and never
          writes.
        </p>
      ) : (
        mayEdit && (
          <form className="card stack" onSubmit={queue}>
            <h2>Start a run</h2>
            <fieldset>
              <legend>Scenario</legend>
              {choices.map((s) => (
                <label key={s.number} className="choice">
                  <input
                    type="radio"
                    name="scenario"
                    value={s.number}
                    checked={s.number === chosen}
                    onChange={() => setPicked(s.number)}
                  />
                  <span>
                    {s.number}. {s.title} <span className="muted">· {s.rule}</span>
                  </span>
                </label>
              ))}
            </fieldset>
            <div className="row">
              {!connected && (
                <label>
                  Mode
                  <select value={mode} onChange={(e) => setMode(e.target.value)}>
                    <option value="normal">normal: delete once</option>
                    <option value="retrying">retrying: saved workflow</option>
                    <option value="guarded">guarded: full design</option>
                  </select>
                </label>
              )}
              <label>
                Users
                <input key={String(connected)} name="users" type="number" min={1} max={5000} defaultValue={connected ? 50 : 500} />
              </label>
              <label>
                To delete
                <input key={String(connected)} name="deletes" type="number" min={1} max={5000} defaultValue={connected ? 10 : 50} />
              </label>
              <label>
                Seed
                <input name="seed" type="number" defaultValue={1} />
              </label>
            </div>
            {!connected && mode === "guarded" && (
              <fieldset className="row">
                <legend>Switch off a guard, to check that the runner notices</legend>
                {GUARDS.map((guard) => (
                  <label key={guard} className="choice">
                    <input type="checkbox" name="guard" value={guard} /> {guard}
                  </label>
                ))}
              </fieldset>
            )}
            <p className="muted">
              {connected
                ? "A run creates fake users through the app's own API and deletes some. It refuses stores not marked as a test environment."
                : "A run erases all data in the environment's test stores first."}
            </p>
            {!online && <p className="muted">No runner is online. The run waits in the queue until one is.</p>}
            <Problem message={start.error} />
            <button disabled={start.busy}>Queue run</button>
          </form>
        )
      )}

      <WatchList
        path={`${base}/environments/${id}/watch`}
        explain={environment.kind === "production" || hasConnected}
      />

      {/* The assistant reads the sample app's stores only, so a connected app is not sent to it. */}
      {!hasConnected && <DataMap path={`${base}/environments/${id}/data-map`} mayDecide={mayEdit} />}

      <section className="card">
        <h2>Runs</h2>
        <Problem message={runs.error} />
        {runs.data?.length === 0 && <p className="muted">None yet.</p>}
        {!!runs.data?.length && (
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>Queued</th>
                  <th>Scenario</th>
                  <th>Mode</th>
                  <th>State</th>
                  <th>Came back</th>
                </tr>
              </thead>
              <tbody>
                {runs.data.map((run) => (
                  <tr key={run.id}>
                    <td>
                      <a href={`#/runs/${run.id}`}>{time(run.createdAt)}</a>
                    </td>
                    <td>{run.scenario}</td>
                    <td>
                      {run.mode}
                      {run.disabledGuards && <span className="muted"> without {run.disabledGuards}</span>}
                    </td>
                    <td>
                      <State state={run.state} />
                    </td>
                    <td>{run.result?.cameBack ?? ""}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </>
  );
}
