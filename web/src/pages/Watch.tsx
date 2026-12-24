import type { AlertChannel, Watch, Workspace } from "../api";
import { useResource } from "../hooks";
import { date, Head, hour, plural, Problem, storeName, when } from "../ui";

function every(seconds: number) {
  return seconds === 0
    ? "Only when asked"
    : seconds % 86_400 === 0
      ? plural(seconds / 86_400, "day")
      : seconds % 3600 === 0
        ? plural(seconds / 3600, "hour")
        : seconds >= 60
          ? plural(Math.round(seconds / 60), "minute")
          : plural(seconds, "second");
}

const keep = (text: string) => plural(Number(text.slice(0, -1)), text.endsWith("h") ? "hour" : "day");

export function Watching({ workspace }: { workspace: Workspace }) {
  const base = `/api/workspaces/${workspace.id}`;
  const watch = useResource<Watch>(`${base}/watch`, 5000);
  const channels = useResource<AlertChannel[]>(workspace.role === "OWNER" ? `${base}/alert-channels` : "");

  if (!watch.data) {
    return watch.error ? <Problem message={watch.error} /> : <p className="loading">Loading…</p>;
  }
  const { users, returned, everReturned, lastChecked, since, results } = watch.data;
  const stores = [...new Set(results.map((r) => r.store))];
  const people = new Map<string, typeof results>();
  for (const r of results) {
    const key = `${r.environment} ${r.subject}`;
    people.set(key, [...(people.get(key) ?? []), r]);
  }
  const environments = new Set(results.map((r) => r.environment)).size;

  return (
    <>
      <Head
        title={
          users === 0
            ? "No erased users are being watched"
            : returned
              ? `${plural(returned, "erased user")} ${returned === 1 ? "is" : "are"} back`
              : everReturned
                ? `${plural(everReturned, "erased user")} came back and ${everReturned === 1 ? "has" : "have"} gone again`
                : "No erased user has returned"
        }
      >
        The runner looks for recently erased users in your stores. It only reads, and it never causes faults here.
      </Head>

      {users === 0 ? (
        <>
          <p>On the machine beside your stores, list the users already erased and look for them regularly:</p>
          <pre className="block">
            ./pod watch add --app pod.yaml --from erased.csv{"\n"}./pod watch run --app pod.yaml --every 21600 --send
          </pre>
        </>
      ) : (
        <>
          <div className="stats">
            <div className="panel">
              <span className="big">{users.toLocaleString("en-GB")}</span>
              erased {users === 1 ? "user" : "users"} being watched
            </div>
            <div className="panel">
              <span className={everReturned ? "big bad" : "big"}>{everReturned.toLocaleString("en-GB")}</span>
              returned since {date(since!)}
            </div>
            <div className="panel">
              <span className="big">{hour(lastChecked!)}</span>
              last recheck, {date(lastChecked!)}
            </div>
          </div>

          <h2>Recently erased users</h2>
          <div className="scroll">
            <table className="watch">
              <thead>
                <tr>
                  <th>User (hashed)</th>
                  {environments > 1 && <th>Where</th>}
                  <th>On the list since</th>
                  {stores.map((s) => (
                    <th key={s}>{storeName(s)}</th>
                  ))}
                </tr>
              </thead>
              <tbody>
                {[...people].map(([key, rows]) => (
                  <tr key={key}>
                    <td>
                      <code>{rows[0].subject}</code>
                    </td>
                    {environments > 1 && <td>{rows[0].environment}</td>}
                    <td>{rows[0].added ? when(rows[0].added) : "—"}</td>
                    {stores.map((s) => {
                      const r = rows.find((x) => x.store === s);
                      return (
                        <td key={s}>
                          {r?.state === "RETURNED" ? (
                            <span className="badge badge-bad" title={r.returnedAt ? `First seen ${when(r.returnedAt)}` : ""}>
                              Came back
                            </span>
                          ) : r?.state === "GONE" ? (
                            <>
                              <span className="badge">Gone</span>
                              {r.returnedAt && <div className="bad">Was back {when(r.returnedAt)}</div>}
                            </>
                          ) : r ? (
                            <span className="badge badge-wait">Not read</span>
                          ) : (
                            "—"
                          )}
                        </td>
                      );
                    })}
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <p className="muted">
            {users > people.size && `Showing ${people.size}, those found again first. `}A “Not read” store could not be
            reached at the last look, which is not the same as gone.
          </p>
        </>
      )}

      <h2>How watching works</h2>
      <div className="stats">
        <div className="panel">
          <strong>Recheck every</strong>
          <br />
          {watch.data.every === null ? "Set on the runner" : every(watch.data.every)}
        </div>
        <div className="panel">
          <strong>Stop watching a user after</strong>
          <br />
          {watch.data.keep === null ? "30 days unless the runner says otherwise" : keep(watch.data.keep)}
        </div>
        <div className="panel">
          <strong>If someone returns, alert</strong>
          <br />
          {channels.data?.length ? plural(channels.data.length, "webhook") : <a href="#/settings">Set in Settings</a>}
        </div>
      </div>
      <p className="muted">
        The list of erased IDs stays with your runner, and each ID is dropped when its period ends. How often and how
        long are set where the runner runs.
      </p>
    </>
  );
}
