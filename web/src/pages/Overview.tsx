import type { FormEvent } from "react";
import { post, type AppRecord, type Workspace } from "../api";
import { useAction, useResource } from "../hooks";
import { Problem, State } from "../ui";

export function Overview({ workspace }: { workspace: Workspace }) {
  const base = `/api/workspaces/${workspace.id}`;
  const apps = useResource<AppRecord[]>(`${base}/apps`, 3000);
  const action = useAction();
  const mayEdit = workspace.role !== "AUDITOR";

  function create(event: FormEvent<HTMLFormElement>, path: string) {
    event.preventDefault();
    const form = event.currentTarget;
    const body = Object.fromEntries(new FormData(form));
    void action.run(async () => {
      await post(path, body);
      form.reset();
      await apps.reload();
    });
  }

  return (
    <>
      <h1>Overview</h1>
      <Problem message={apps.error ?? action.error} />
      {apps.data?.length === 0 && <p className="muted">No apps yet. Register the app you want to test.</p>}
      {apps.data?.map((app) => (
        <section key={app.id} className="card">
          <h2>{app.name}</h2>
          {app.environments.length > 0 && (
            <div className="scroll">
              <table>
                <thead>
                  <tr>
                    <th>Environment</th>
                    <th>Runner</th>
                    <th>Latest run</th>
                    <th>Open failures</th>
                    <th>Queued</th>
                  </tr>
                </thead>
                <tbody>
                  {app.environments.map((env) => (
                    <tr key={env.id}>
                      <td>
                        <a href={`#/env/${env.id}`}>{env.name}</a> <span className="tag">{env.kind}</span>
                      </td>
                      <td>
                        {env.runners.some((r) => r.online) ? (
                          <span className="online">online</span>
                        ) : (
                          <span className="muted">offline</span>
                        )}
                      </td>
                      <td>
                        {env.lastRunState && env.lastRunId ? (
                          <a href={`#/runs/${env.lastRunId}`}>
                            <State state={env.lastRunState} />
                          </a>
                        ) : (
                          <span className="muted">none</span>
                        )}
                      </td>
                      <td>{env.openFailures}</td>
                      <td>{env.queued}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
          {mayEdit && (
            <form className="row" onSubmit={(e) => create(e, `${base}/apps/${app.id}/environments`)}>
              <input name="name" aria-label={`New environment of ${app.name}`} placeholder="Environment name" required />
              <select name="kind" aria-label="Kind">
                <option value="test">test</option>
                <option value="production">production</option>
              </select>
              <button className="quiet">Add environment</button>
            </form>
          )}
        </section>
      ))}
      {mayEdit && (
        <form className="row" onSubmit={(e) => create(e, `${base}/apps`)}>
          <input name="name" aria-label="New app name" placeholder="App name" required />
          <button>Add app</button>
        </form>
      )}
    </>
  );
}
