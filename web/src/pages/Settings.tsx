import { useState, type FormEvent } from "react";
import { post, put, remove, type Activity, type AlertChannel, type AppRecord, type CiToken, type Member, type Role,
  type Workspace } from "../api";
import { places } from "../environments";
import { useAction, useResource } from "../hooks";
import { Head, Problem, when } from "../ui";

export function Settings({ workspace }: { workspace: Workspace }) {
  return (
    <>
      <Head title="Settings">People, pull request checks and alerts for the {workspace.name} workspace.</Head>
      <People workspace={workspace} />
      <div className="split">
        <div>{workspace.role !== "AUDITOR" && <PullRequests workspace={workspace} />}</div>
        <Alerts workspace={workspace} />
      </div>
      <RecentActivity workspace={workspace} />
    </>
  );
}

const CAN: Record<Role, string> = {
  OWNER: "Manage access, stores and runs",
  ENGINEER: "Set up apps and run tests",
  AUDITOR: "Read results and reports only",
};
const title = (role: Role) => role[0] + role.slice(1).toLowerCase();

function People({ workspace }: { workspace: Workspace }) {
  const base = `/api/workspaces/${workspace.id}/members`;
  const members = useResource<Member[]>(base);
  const action = useAction();
  const [inviting, setInviting] = useState(false);
  const owner = workspace.role === "OWNER";

  function add(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    void action.run(async () => {
      await post(base, Object.fromEntries(new FormData(form)));
      form.reset();
      setInviting(false);
      await members.reload();
    });
  }

  return (
    <>
      <div className="title-row">
        <h2>People</h2>
        {owner && (
          <button className="quiet" onClick={() => setInviting(!inviting)}>
            Invite someone
          </button>
        )}
      </div>
      {inviting && (
        <form className="row" onSubmit={add}>
          <input name="email" type="email" aria-label="Member's email" placeholder="Email of someone signed up" required />
          <select name="role" aria-label="Role">
            <option value="ENGINEER">Engineer</option>
            <option value="AUDITOR">Auditor</option>
            <option value="OWNER">Owner</option>
          </select>
          <button>Add member</button>
        </form>
      )}
      <Problem message={members.error ?? action.error} />
      <div className="scroll">
        <table className="people">
          <thead>
            <tr>
              <th>Email</th>
              <th>Role</th>
              <th>Can do</th>
              {owner && <th />}
            </tr>
          </thead>
          <tbody>
            {members.data?.map((m) => (
              <tr key={m.accountId}>
                <td>{m.email}</td>
                <td>{title(m.role)}</td>
                <td>{CAN[m.role]}</td>
                {owner && (
                  <td style={{ textAlign: "right" }}>
                    <button
                      className="quiet"
                      onClick={() =>
                        action.run(async () => {
                          await remove(`${base}/${m.accountId}`);
                          await members.reload();
                        })
                      }
                    >
                      Remove
                    </button>
                  </td>
                )}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </>
  );
}

function PullRequests({ workspace }: { workspace: Workspace }) {
  const base = `/api/workspaces/${workspace.id}`;
  const apps = useResource<AppRecord[]>(`${base}/apps`);
  const tests = places(apps.data ?? []).filter((p) => p.environment.kind === "test");
  const [picked, setPicked] = useState<string>();
  const place = tests.find((p) => p.environment.id === picked) ?? tests[0];
  const connected = !!place?.environment.runners.some((r) => r.scenarios.some((n) => n > 100));

  return (
    <>
      <h2>Check every pull request</h2>
      <p>Add this step to GitHub Actions. The job fails if a deletion rule is broken or nothing was proved.</p>
      <Problem message={apps.error} />
      <pre className="block">
        {`- uses: OWNER/REPOSITORY/ci@REF
  with:
    server: ${window.location.origin}
    token: \${{ secrets.POD_TOKEN }}
    scenarios: "${connected ? "101,102,103" : "1,2"}"${connected ? "" : "\n    mode: guarded"}`}
      </pre>
      <p className="muted">
        Replace OWNER/REPOSITORY/ci@REF with this tool’s repository and a commit you chose. The server must be one
        GitHub can reach.
      </p>
      {apps.data && tests.length === 0 && <p className="muted">Add a test environment first.</p>}
      {place && (
        <>
          {tests.length > 1 && (
            <label>
              Tokens for
              <select value={place.environment.id} onChange={(e) => setPicked(e.target.value)}>
                {tests.map((p) => (
                  <option key={p.environment.id} value={p.environment.id}>
                    {p.app} / {p.environment.name}
                  </option>
                ))}
              </select>
            </label>
          )}
          <Tokens key={place.environment.id} base={base} environment={place.environment.id} />
        </>
      )}
    </>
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
        <table>
          <thead>
            <tr>
              <th>Token</th>
              <th>Last used</th>
              <th />
            </tr>
          </thead>
          <tbody>
            {tokens.data.map((t) => (
              <tr key={t.id}>
                <td>{t.name}</td>
                <td>{t.lastUsed ? when(t.lastUsed) : "Never"}</td>
                <td style={{ textAlign: "right" }}>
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
      )}
      <form className="row" onSubmit={add}>
        <input name="name" aria-label="Token name" placeholder="Token name" required />
        <button className="quiet">Make token</button>
      </form>
      {made && (
        <div className="panel" style={{ marginTop: "0.6rem" }}>
          Keep this in your CI’s secrets as POD_TOKEN. It is not shown again.
          <pre className="block" data-testid="ci-token">
            {made}
          </pre>
        </div>
      )}
    </>
  );
}

const EVENTS: [string, string, string][] = [
  ["user-returned", "A deleted user returns", "Found by watching. Sent straight away."],
  ["run-broken", "A run fails", "Any run, scheduled or not."],
  ["runner-offline", "A runner goes offline", "After 10 minutes without a word."],
  ["run-recovered", "A run passes again after failing", "Same scenario, mode and environment."],
];

function Alerts({ workspace }: { workspace: Workspace }) {
  const base = `/api/workspaces/${workspace.id}`;
  const owner = workspace.role === "OWNER";
  const chosen = useResource<{ events: string[] }>(`${base}/alert-events`);
  const channels = useResource<AlertChannel[]>(owner ? `${base}/alert-channels` : "", 5000);
  const action = useAction();

  function add(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    void action.run(async () => {
      await post(`${base}/alert-channels`, Object.fromEntries(new FormData(form)));
      form.reset();
      await channels.reload();
    });
  }

  return (
    <div>
      <h2>Alert me when</h2>
      <Problem message={chosen.error ?? channels.error ?? action.error} />
      <div className="alerts" style={{ borderTop: "1.5px solid var(--ink)" }}>
        {EVENTS.map(([kind, name, note]) => (
          <label key={kind}>
            <input
              type="checkbox"
              disabled={!owner || !chosen.data || action.busy}
              checked={!!chosen.data?.events.includes(kind)}
              onChange={(e) =>
                action.run(async () => {
                  const events = chosen.data!.events.filter((k) => k !== kind);
                  await put(`${base}/alert-events`, { events: e.target.checked ? [...events, kind] : events });
                  await chosen.reload();
                })
              }
            />
            <span>
              {name}
              <small>{note}</small>
            </span>
          </label>
        ))}
      </div>
      {owner ? (
        <>
          <p className="muted" style={{ marginTop: "0.8rem" }}>
            Alerts are sent to webhooks, such as a Slack incoming webhook.
          </p>
          {!!channels.data?.length && (
            <table>
              <tbody>
                {channels.data.map((c) => (
                  <tr key={c.id}>
                    <td style={{ overflowWrap: "anywhere" }}>
                      {c.url}
                      {c.lastError && <div className="bad">Last attempt: {c.lastError}</div>}
                    </td>
                    <td style={{ textAlign: "right" }}>
                      <button
                        className="quiet"
                        onClick={() =>
                          action.run(async () => {
                            await remove(`${base}/alert-channels/${c.id}`);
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
          )}
          <form className="row" onSubmit={add}>
            <input name="url" type="url" aria-label="Webhook address" placeholder="https://…" required />
            <button className="quiet">Add webhook</button>
          </form>
        </>
      ) : (
        <p className="muted">Only owners change alerts.</p>
      )}
    </div>
  );
}

const DID: Record<string, (detail: string) => string> = {
  "run.create": (d) => `Started a run: ${d}`,
  "run.cancel": () => "Cancelled a run",
  "report.create": () => "Made a signed report",
  "app.create": (d) => `Added the app ${d}`,
  "environment.create": (d) => `Added an environment: ${d}`,
  "runner.create": (d) => `Added the runner ${d}`,
  "runner.register": () => "A runner registered",
  "workspace.create": (d) => `Created the workspace ${d}`,
  "member.add": (d) => `Added ${d.toLowerCase()}`,
  "member.remove": () => "Removed a member",
  "schedule.set": (d) => `Scheduled scenarios ${d} every day`,
  "schedule.remove": () => "Stopped a daily run",
  "alert-channel.add": (d) => `Added a webhook to ${d}`,
  "alert-channel.remove": () => "Removed a webhook",
  "alerts.choose": () => "Changed what to be alerted about",
  "ci-token.create": (d) => `Made the CI token ${d}`,
  "ci-token.revoke": () => "Revoked a CI token",
  "data-map.confirmed": (d) => `Marked as personal data: ${d}`,
  "data-map.rejected": (d) => `Marked as not personal: ${d}`,
};

function RecentActivity({ workspace }: { workspace: Workspace }) {
  const activity = useResource<Activity[]>(`/api/workspaces/${workspace.id}/activity`, 5000);
  return (
    <>
      <h2>Recent activity</h2>
      <Problem message={activity.error} />
      <div className="scroll">
        <table className="activity">
          <thead>
            <tr>
              <th>When</th>
              <th>Who</th>
              <th>What</th>
            </tr>
          </thead>
          <tbody>
            {activity.data?.map((a, i) => (
              <tr key={`${a.at}-${i}`}>
                <td>{when(a.at)}</td>
                <td>{a.who ?? "The server"}</td>
                <td>{DID[a.action]?.(a.detail ?? "") ?? `${a.action} ${a.detail ?? ""}`}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </>
  );
}
