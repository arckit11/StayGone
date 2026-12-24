import type { AppRecord, Failure, Run, RunDetail, RunEvent, Schedule, Summary, Watch, Workspace } from "../api";
import { failureTitle } from "../failures";
import { useResource } from "../hooks";
import { modeName, scenarioName } from "../scenarios";
import { Lanes, Legend, story } from "../timeline";
import { date, Head, hour, list, plural, Problem, Result, result, storeName, when } from "../ui";

// Kafka is a log: what is still readable there was kept, and did not come back.
const live = (stores: string[]) => stores.filter((s) => s !== "kafka" && s !== "-");

/** An open failure in which deleted users are readable again in a store that serves the app. */
const broughtBack = (f: Failure) => f.rule === 2 && live(f.stores).length > 0;

export function Overview({ workspace }: { workspace: Workspace }) {
  const base = `/api/workspaces/${workspace.id}`;
  const summary = useResource<Summary>(`${base}/overview`, 5000);
  const apps = useResource<AppRecord[]>(`${base}/apps`, 5000);
  const runs = useResource<Run[]>(`${base}/runs`, 5000);
  const schedules = useResource<Schedule[]>(`${base}/schedules`, 30_000);
  const watch = useResource<Watch>(`${base}/watch`, 10_000);

  const all = summary.data?.apps ?? [];
  const failures = summary.data?.failures ?? [];
  const finished = all.filter((a) => a.runId);
  const latest = [...finished].sort((a, b) => Date.parse(b.finishedAt!) - Date.parse(a.finishedAt!));
  // A newer run in another mode does not close a failure, so the page leads with what still fails.
  const featuredId =
    latest.find((a) => a.cameBack > 0)?.runId ??
    failures.find(broughtBack)?.runId ??
    latest.find((a) => a.state === "BROKEN")?.runId ??
    failures[0]?.runId ??
    latest[0]?.runId;
  const detail = useResource<RunDetail>(featuredId ? `${base}/runs/${featuredId}` : "");
  const events = useResource<RunEvent[]>(featuredId ? `${base}/runs/${featuredId}/events` : "");
  const drawn = detail.data && events.data ? story(detail.data.run, events.data) : undefined;

  if (!summary.data) {
    return summary.error ? <Problem message={summary.error} /> : <p className="loading">Loading…</p>;
  }

  const appsBack = new Set([
    ...finished.filter((a) => a.cameBack > 0).map((a) => a.app),
    ...failures.filter(broughtBack).map((f) => f.app),
  ]).size;
  const appsBroken = new Set([
    ...finished.filter((a) => a.state === "BROKEN").map((a) => a.app),
    ...failures.map((f) => f.app),
  ]).size;
  const title =
    all.length === 0
      ? "Set up your first app"
      : appsBack > 0
        ? `Deleted users came back in ${appsBack} of ${plural(all.length, "app")}`
        : appsBroken > 0
          ? `A deletion rule is broken in ${appsBroken} of ${plural(all.length, "app")}`
          : finished.length === 0
            ? "No test has finished yet"
            : finished.every((a) => a.state === "PASSED")
              ? "No deleted user came back"
              : "The latest tests proved nothing";

  const shown = detail.data;
  const cameBack = shown?.run.result?.cameBack ?? 0;
  // A run of the same app that passed after the one shown: often the same scenario with the fix on.
  const newer = latest.find(
    (a) => a.app === shown?.app && a.state === "PASSED" && a.runNumber! > (shown?.run.number ?? 0),
  );
  const newerMode = runs.data?.find((r) => r.id === newer?.runId)?.mode;

  let about = "Register the app you want to test, and put a runner beside its stores.";
  if (all.length > 0 && !featuredId) {
    about = "Choose scenarios and start a run to see whether deleted data returns.";
  } else if (featuredId) {
    about = detail.error ?? "";
    if (shown) {
      const { run } = shown;
      const stores = [...new Set(live(shown.findings.filter((f) => f.rule <= 2).map((f) => f.store)))];
      const what = `${shown.app}, run ${run.number}: ${scenarioName(run.scenario).toLowerCase()}, ${modeName(run.mode).toLowerCase()} mode.`;
      about =
        cameBack > 0
          ? `${what} ${plural(cameBack, "deleted user")} came back` +
            (stores.length ? ` to ${list(stores.map(storeName))}.` : ".")
          : run.state === "BROKEN"
            ? `${what} A deletion rule was broken.`
            : run.state === "PASSED"
              ? `${what} Every deleted user stayed gone.`
              : `${what} The run was not valid, and is not a pass.`;
      if (newer) {
        about +=
          ` The newer run ${newer.runNumber}` +
          (newerMode ? `, in ${modeName(newerMode).toLowerCase()} mode,` : "") +
          " stayed gone.";
      }
    }
  }

  const failingApps = [...new Set(failures.map((f) => f.app))];
  const last = latest[0];
  const watched = !watch.data?.users
    ? "No erased users are being rechecked yet."
    : `Last at ${hour(watch.data.lastChecked!)}. ` +
      (watch.data.everReturned
        ? `${watch.data.everReturned.toLocaleString("en-GB")} found again since watching began, ` +
          `${watch.data.returned.toLocaleString("en-GB")} still there.`
        : `None has returned since watching began on ${date(watch.data.since!)}.`);
  const appOf = (environmentId: string) =>
    apps.data?.find((a) => a.environments.some((e) => e.id === environmentId))?.name;

  function next(appId: string, ciUsed: boolean) {
    const environments = apps.data?.find((a) => a.id === appId)?.environments.map((e) => e.id) ?? [];
    const times = schedules.data?.filter((s) => environments.includes(s.environmentId)).map((s) => s.nextAt).sort();
    return times?.length ? when(times[0]) : ciUsed ? "On the next CI job" : "Not scheduled";
  }

  return (
    <>
      <Head
        title={title}
        actions={
          all.length === 0 ? (
            <a className="button" href="#/setup">
              Set up an app
            </a>
          ) : (
            <>
              {featuredId && (
                <a className="button" href={`#/live/${featuredId}`}>
                  See what happened
                </a>
              )}
              <a className={featuredId ? "button quiet" : "button"} href="#/scenarios">
                New run
              </a>
            </>
          )
        }
      >
        {about}
      </Head>

      {all.length > 0 && (
        <>
          <div className="tiles">
            <a className={`tile${cameBack > 0 ? " alert" : ""}`} href={featuredId ? `#/live/${featuredId}` : "#/scenarios"}>
              <span>Deleted users back</span>
              <strong>{shown && shown.run.state !== "INVALID" ? `${cameBack} of ${shown.run.deletes}` : "—"}</strong>
              <small>
                {!shown
                  ? "No finished run yet"
                  : shown.run.state === "INVALID"
                    ? `Run ${shown.run.number} was not valid`
                    : `In run ${shown.run.number}, ${shown.app}`}
              </small>
            </a>
            <a className={`tile${failures.length ? " alert" : ""}`} href="#/failures">
              <span>Open failures</span>
              <strong>{failures.length}</strong>
              <small>{failures.length ? `In ${list(failingApps)}` : "No latest run breaks a rule"}</small>
            </a>
            <a className="tile" href={last ? `#/live/${last.runId}` : "#/scenarios"}>
              <span>Latest run</span>
              <strong>{last ? result(last.state!, last.cameBack)[0] : "None yet"}</strong>
              <small>{last ? `${last.app}, run ${last.runNumber} · ${when(last.finishedAt!)}` : "Start one in Scenarios"}</small>
            </a>
            <a className={`tile${watch.data?.returned ? " alert" : ""}`} href="#/watch">
              <span>Erased users rechecked</span>
              <strong>{watch.data ? watch.data.users.toLocaleString("en-GB") : "—"}</strong>
              <small>{watched}</small>
            </a>
          </div>

          {drawn && shown && (
            <section className="card">
              <div className="title-row">
                <h2>
                  {shown.app}, run {shown.run.number}
                </h2>
                <Legend />
              </div>
              <Lanes story={drawn} />
            </section>
          )}

          <div className="split overview-split">
            <div>
              <h2>Open failures</h2>
              {failures.length === 0 ? (
                <p className="muted">None.</p>
              ) : (
                <div className="scroll">
                  <table>
                    <thead>
                      <tr>
                        <th>Failure</th>
                        <th>Seen in</th>
                      </tr>
                    </thead>
                    <tbody>
                      {failures.slice(0, 5).map((f) => (
                        <tr key={`${f.runId}-${f.rule}`}>
                          <td>
                            <a href={`#/failures/${f.runId}/${f.rule}`}>{failureTitle(f.scenario, f.rule, f.stores)}</a>
                          </td>
                          <td className="nowrap">
                            {f.brokenRuns} of {plural(f.runs, "run")}
                          </td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
              {failures.length > 5 && (
                <p>
                  <a href="#/failures">All {failures.length} failures</a>
                </p>
              )}
            </div>
            <div>
              <h2>Recent runs</h2>
              {!runs.data?.length ? (
                <p className="muted">None.</p>
              ) : (
                <div className="scroll">
                  <table>
                    <thead>
                      <tr>
                        <th>Run</th>
                        <th>Scenario</th>
                        <th>Mode</th>
                        <th>Result</th>
                        <th>Started</th>
                      </tr>
                    </thead>
                    <tbody>
                      {runs.data.slice(0, 5).map((r) => (
                        <tr key={r.id}>
                          <td className="nowrap">
                            <a href={`#/live/${r.id}`}>Run {r.number}</a>
                          </td>
                          <td>
                            {scenarioName(r.scenario)}
                            {all.length > 1 && <small className="under">{appOf(r.environmentId)}</small>}
                          </td>
                          <td>{modeName(r.mode)}</td>
                          <td>
                            <Result state={r.state} cameBack={r.result?.cameBack} />
                          </td>
                          <td className="nowrap">{when(r.startedAt ?? r.createdAt)}</td>
                        </tr>
                      ))}
                    </tbody>
                  </table>
                </div>
              )}
            </div>
          </div>

          <h2>Your apps</h2>
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>App</th>
                  <th>Last run</th>
                  <th>Result</th>
                  <th>Most affected</th>
                  <th>Next run</th>
                </tr>
              </thead>
              <tbody>
                {all.map((a) => {
                  const environment = apps.data?.find((x) => x.id === a.appId)?.environments[0]?.id;
                  return (
                    <tr key={a.appId}>
                      <td>
                        <a href={environment ? `#/setup/${environment}` : "#/setup"}>{a.app}</a>
                      </td>
                      <td>{a.finishedAt ? when(a.finishedAt) : "Never"}</td>
                      <td>{a.state ? <Result state={a.state} cameBack={a.cameBack} /> : "—"}</td>
                      <td>{a.stores.map(storeName).join(", ") || (a.state ? "None" : "—")}</td>
                      <td>{next(a.appId, a.ciUsed)}</td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        </>
      )}
    </>
  );
}
