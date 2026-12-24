import { useState, type FormEvent } from "react";
import { post, type AppRecord, type Run, type RunEvent, type Workspace } from "../api";
import { choosePlace, isConnected, places } from "../environments";
import { useAction, useResource } from "../hooks";
import { Head, plural, Problem, storeName } from "../ui";
import { DataMap } from "./DataMap";

/** What the sample app keeps in each store. A connected app's stores are its own, and are not guessed at. */
const SAMPLE_HOLDS: Record<string, string> = {
  postgres: "Accounts and tickets",
  qdrant: "Ticket embeddings",
  redis: "Cached AI answers",
  kafka: "Ticket events",
  "guard-db": "The guard library’s per-user keys",
  "dead-letter": "Events that could not be indexed",
};

function ago(iso: string) {
  const seconds = Math.max(0, Math.round((Date.now() - Date.parse(iso)) / 1000));
  return seconds < 90
    ? `${plural(seconds, "second")} ago`
    : seconds < 5400
      ? `${plural(Math.round(seconds / 60), "minute")} ago`
      : seconds < 129_600
        ? `${plural(Math.round(seconds / 3600), "hour")} ago`
        : `${plural(Math.round(seconds / 86_400), "day")} ago`;
}

export function Setup({ workspace, environment: wanted }: { workspace: Workspace; environment?: string }) {
  const base = `/api/workspaces/${workspace.id}`;
  const apps = useResource<AppRecord[]>(`${base}/apps`, 3000);
  const action = useAction();
  const [token, setToken] = useState<{ environment: string; token: string }>();
  const mayEdit = workspace.role !== "AUDITOR";
  const all = places(apps.data ?? []);
  const place = choosePlace(all, wanted);
  const environment = place?.environment;
  const id = environment?.id;

  // What the newest finished run read tells which stores the runner could really see its test users in.
  const runs = useResource<Run[]>(id ? `${base}/runs?environment=${id}` : "", 5000);
  const last = runs.data?.find((r) => r.state === "PASSED" || r.state === "BROKEN");
  const events = useResource<RunEvent[]>(last ? `${base}/runs/${last.id}/events` : "");
  const found = new Set(events.data?.flatMap((e) => (e.type === "OBSERVATION" ? Object.keys(e.data!.found) : [])));

  function submit(event: FormEvent<HTMLFormElement>, path: string, then?: (made: any) => void) {
    event.preventDefault();
    const form = event.currentTarget;
    const body = Object.fromEntries(new FormData(form));
    void action.run(async () => {
      const made = await post<any>(path, body);
      then?.(made);
      form.reset();
      await apps.reload();
    });
  }

  if (!apps.data) {
    return apps.error ? <Problem message={apps.error} /> : <p className="loading">Loading…</p>;
  }

  const runners = environment?.runners ?? [];
  const online = runners.filter((r) => r.online);
  const lastSeen = runners.map((r) => r.lastSeen).filter(Boolean).sort().at(-1);
  const connected = !!environment && isConnected(environment);
  const stores = [...new Set([...runners.flatMap((r) => r.stores), ...found])];
  const production = environment?.kind === "production";

  return (
    <>
      <Head
        title={place ? `${place.app} setup` : "Set up your first app"}
        actions={
          <>
            {all.length > 1 && (
              <select
                aria-label="Environment"
                value={id}
                onChange={(e) => (window.location.hash = `#/setup/${e.target.value}`)}
              >
                {all.map((p) => (
                  <option key={p.environment.id} value={p.environment.id}>
                    {p.app} / {p.environment.name}
                  </option>
                ))}
              </select>
            )}
            {environment && !production && (
              <a className="button" href={`#/scenarios/${id}`}>
                Choose scenarios
              </a>
            )}
          </>
        }
      >
        {!environment
          ? "Add the app you want to test, then an environment of it that may safely be broken."
          : production
            ? `${environment.name} is production. Faults are never injected here; only watching, which reads.`
            : online.length
              ? `The runner for ${environment.name} is connected. Confirm where personal data is stored, then choose scenarios.`
              : `Connect a runner to ${environment.name} so that runs can start.`}
      </Head>

      {environment && (
        <>
          <div className="panel split">
            <div>
              <h3>
                {online.length
                  ? "Runner is online"
                  : runners.some((r) => r.lastSeen)
                    ? "Runner is offline"
                    : "No runner yet"}
              </h3>
              <p>
                {lastSeen
                  ? `Installed beside your ${environment.name} stores. Last heard from ${ago(lastSeen)}.`
                  : "A runner is a small program that sits next to your stores and only calls out."}
              </p>
              {runners.map((r) => (
                <div key={r.id}>
                  {r.name}:{" "}
                  <span className={r.online ? "runner-online" : "muted"}>
                    {r.online ? "online" : r.registered ? "offline" : "waiting to register"}
                  </span>
                </div>
              ))}
              {mayEdit && (
                <form
                  className="row"
                  onSubmit={(e) =>
                    submit(e, `${base}/environments/${id}/runners`, (made) =>
                      setToken({ environment: id!, token: made.registrationToken }),
                    )
                  }
                >
                  <input name="name" aria-label="Runner name" placeholder="Runner name" required />
                  <button className="quiet">Add runner</button>
                </form>
              )}
            </div>
            <p>Passwords and user IDs stay with the runner. This page receives only hashed IDs and results.</p>
          </div>
          {token?.environment === id && (
            <div className="panel" style={{ marginTop: "0.6rem" }}>
              Run this on the machine beside your stores. The token works once, for an hour, and is not shown again.
              <pre className="block" data-testid="register-command">
                ./pod agent --server {window.location.origin} --register {token!.token}
              </pre>
              For an app of your own, add <code>--app pod.yaml</code>.
            </div>
          )}

          <h2>Connected stores</h2>
          {stores.length === 0 ? (
            <p className="muted">None reported yet. They appear when a runner connects.</p>
          ) : (
            <div className="scroll">
              <table>
                <thead>
                  <tr>
                    <th>Store</th>
                    <th>Holds</th>
                    <th>Check before deleting</th>
                    <th>Status</th>
                  </tr>
                </thead>
                <tbody>
                  {stores.map((store) => (
                    <tr key={store}>
                      <td>{storeName(store)}</td>
                      <td>{connected ? "As your runner’s config says" : (SAMPLE_HOLDS[store] ?? "Test data")}</td>
                      {/* A run is valid only if every probe found every user before anything was deleted. */}
                      <td>{found.has(store) ? "Found test user" : "Not run yet"}</td>
                      <td>
                        <span className={found.has(store) ? "badge" : "badge badge-wait"}>
                          {found.has(store) ? "Ready" : "Needs a check"}
                        </span>
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}

          {/* The assistant reads the sample app's stores only, so a connected app is not sent to it. */}
          {!connected && !production && <DataMap path={`${base}/environments/${id}/data-map`} mayDecide={mayEdit} />}
        </>
      )}

      <h2>Apps and environments</h2>
      <Problem message={apps.error ?? action.error} />
      {apps.data.length > 0 && (
        <table className="plain">
          <tbody>
            {apps.data.map((app) => (
              <tr key={app.id}>
                <td>{app.name}</td>
                <td>
                  {app.environments.map((e) => (
                    <span key={e.id} style={{ marginRight: "1rem" }}>
                      <a href={`#/setup/${e.id}`}>{e.name}</a> <span className="muted">{e.kind}</span>
                    </span>
                  ))}
                </td>
                <td>
                  {mayEdit && (
                    <form
                      className="actions"
                      style={{ justifyContent: "flex-end" }}
                      onSubmit={(e) =>
                        submit(e, `${base}/apps/${app.id}/environments`, (made) => {
                          window.location.hash = `#/setup/${made.id}`;
                        })
                      }
                    >
                      <input name="name" aria-label={`New environment of ${app.name}`} placeholder="Environment name" required />
                      <select name="kind" aria-label="Kind">
                        <option value="test">test</option>
                        <option value="production">production</option>
                      </select>
                      <button className="quiet">Add environment</button>
                    </form>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {mayEdit && (
        <form className="row" onSubmit={(e) => submit(e, `${base}/apps`)}>
          <input name="name" aria-label="New app name" placeholder="App name" required />
          <button className="quiet">Add app</button>
        </form>
      )}
    </>
  );
}
