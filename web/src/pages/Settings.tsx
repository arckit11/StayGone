import { useState, type FormEvent } from "react";
import { post, remove, type AlertChannel, type AppRecord, type CiToken, type Workspace } from "../api";
import { useAction, useResource } from "../hooks";
import { Problem, time } from "../ui";
import { Members } from "./Members";

export function Settings({ workspace }: { workspace: Workspace }) {
  return (
    <>
      <h1>Settings</h1>
      <Members workspace={workspace} />
      {workspace.role === "OWNER" && <AlertChannels workspace={workspace} />}
      {workspace.role !== "AUDITOR" && <CiTokens workspace={workspace} />}
    </>
  );
}

function AlertChannels({ workspace }: { workspace: Workspace }) {
  const base = `/api/workspaces/${workspace.id}/alert-channels`;
  const channels = useResource<AlertChannel[]>(base, 5000);
  const action = useAction();

  function add(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    void action.run(async () => {
      await post(base, Object.fromEntries(new FormData(form)));
      form.reset();
      await channels.reload();
    });
  }

  return (
    <section className="card">
      <h2>Alert channels</h2>
      <p className="muted">
        A webhook is sent a short JSON message when a watched user is found again, or a test run breaks a rule.
      </p>
      <Problem message={channels.error ?? action.error} />
      {!!channels.data?.length && (
        <div className="scroll">
          <table>
            <thead>
              <tr>
                <th>Address</th>
                <th>Delivery</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {channels.data.map((c) => (
                <tr key={c.id}>
                  <td>{c.url}</td>
                  <td>{c.lastError ? <span className="bad">last attempt: {c.lastError}</span> : c.waiting ? "sending" : "ok"}</td>
                  <td>
                    <button
                      className="quiet"
                      onClick={() =>
                        action.run(async () => {
                          await remove(`${base}/${c.id}`);
                          await channels.reload();
                        })
                      }
                    >
                      Remove
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <form className="row" onSubmit={add}>
        <input name="url" type="url" aria-label="Webhook address" placeholder="https://…" required />
        <button className="quiet">Add webhook</button>
      </form>
    </section>
  );
}

function CiTokens({ workspace }: { workspace: Workspace }) {
  const base = `/api/workspaces/${workspace.id}`;
  const apps = useResource<AppRecord[]>(`${base}/apps`);
  const environments =
    apps.data?.flatMap((app) =>
      app.environments.filter((e) => e.kind === "test").map((e) => ({ id: e.id, name: `${app.name} / ${e.name}` })),
    ) ?? [];
  const [picked, setPicked] = useState<string>();
  const chosen = environments.find((e) => e.id === picked)?.id ?? environments[0]?.id;

  return (
    <section className="card">
      <h2>CI tokens</h2>
      <p className="muted">A token lets a CI job run tests in one test environment, and read their results.</p>
      <Problem message={apps.error} />
      {apps.data && environments.length === 0 && <p className="muted">Add a test environment first.</p>}
      {chosen && (
        <>
          <label>
            Environment
            <select value={chosen} onChange={(e) => setPicked(e.target.value)}>
              {environments.map((e) => (
                <option key={e.id} value={e.id}>
                  {e.name}
                </option>
              ))}
            </select>
          </label>
          <Tokens key={chosen} base={base} environment={chosen} />
        </>
      )}
    </section>
  );
}

function Tokens({ base, environment }: { base: string; environment: string }) {
  const path = `${base}/environments/${environment}/ci-tokens`;
  const tokens = useResource<CiToken[]>(path);
  const action = useAction();
  const [made, setMade] = useState<string>();

  function add(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    void action.run(async () => {
      setMade((await post<{ token: string }>(path, Object.fromEntries(new FormData(form)))).token);
      form.reset();
      await tokens.reload();
    });
  }

  return (
    <>
      <Problem message={tokens.error ?? action.error} />
      {!!tokens.data?.length && (
        <div className="scroll">
          <table>
            <thead>
              <tr>
                <th>Name</th>
                <th>Made</th>
                <th>Last used</th>
                <th />
              </tr>
            </thead>
            <tbody>
              {tokens.data.map((t) => (
                <tr key={t.id}>
                  <td>{t.name}</td>
                  <td>{time(t.createdAt)}</td>
                  <td>{t.lastUsed ? time(t.lastUsed) : "never"}</td>
                  <td>
                    <button
                      className="quiet"
                      onClick={() =>
                        action.run(async () => {
                          await remove(`${base}/ci-tokens/${t.id}`);
                          setMade(undefined);
                          await tokens.reload();
                        })
                      }
                    >
                      Revoke
                    </button>
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
      <form className="row" onSubmit={add}>
        <input name="name" aria-label="Token name" placeholder="Token name" required />
        <button className="quiet">Make token</button>
      </form>
      {made && (
        <div className="notice">
          <p>Keep this in your CI's secrets as POD_TOKEN. It is not shown again.</p>
          <pre data-testid="ci-token">{made}</pre>
        </div>
      )}
    </>
  );
}
