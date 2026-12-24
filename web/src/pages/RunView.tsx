import { useEffect, useState } from "react";
import { post, type Finding, type Run, type RunEvent, type Scenario, type Workspace } from "../api";
import { useAction, useResource } from "../hooks";
import { Problem, State, time } from "../ui";

/** Follows the server's stream. The browser reconnects by itself and asks only for what it has not seen. */
function useLiveRun(path: string) {
  const [run, setRun] = useState<Run>();
  const [events, setEvents] = useState<RunEvent[]>([]);
  const [lost, setLost] = useState(false);

  useEffect(() => {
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

/** Seconds from the first event of the same attempt. */
function since(events: RunEvent[], event: RunEvent) {
  const first = events.find((e) => e.attempt === event.attempt)!;
  return (Date.parse(event.at) - Date.parse(first.at)) / 1000;
}

function Timeline({ events }: { events: RunEvent[] }) {
  if (events.length === 0) {
    return <p className="muted">Nothing has happened yet.</p>;
  }
  return (
    <ol className="timeline">
      {events.map((event, i) => {
        return (
          <li key={event.id} className={`event event-${event.type.toLowerCase()}`}>
            {(i === 0 || events[i - 1].attempt !== event.attempt) && event.attempt > 1 && (
              <span className="attempt">Attempt {event.attempt}</span>
            )}
            <span className="at">+{since(events, event).toFixed(1)}s</span>
            <span className="what">
              {event.type === "OBSERVATION" && event.data ? (
                <>
                  Read every store ({event.data.when}): {event.data.complete} of {event.data.deleted} reported
                  complete
                  <span className="chips">
                    {Object.entries(event.data.found).map(([store, count]) => (
                      <span key={store} className={count ? "chip held" : "chip"}>
                        {store} {count}
                      </span>
                    ))}
                  </span>
                </>
              ) : (
                event.message
              )}
            </span>
          </li>
        );
      })}
    </ol>
  );
}

/** How many erased users each store still held, each time the runner looked. */
function StoreStates({ events }: { events: RunEvent[] }) {
  const looks = events.filter((e) => e.type === "OBSERVATION" && e.data);
  if (looks.length === 0) {
    return null;
  }
  // Which stores there are depends on the runner, so they are taken from what it read.
  const stores = [...new Set(looks.flatMap((look) => Object.keys(look.data!.found)))];
  return (
    <section className="card">
      <h2>Erased users still found, by store</h2>
      <div className="scroll">
        <table className="states">
          <thead>
            <tr>
              <th>Store</th>
              {looks.map((look) => (
                <th key={look.id}>
                  {look.data!.when} <span className="muted">+{since(events, look).toFixed(1)}s</span>
                </th>
              ))}
            </tr>
          </thead>
          <tbody>
            {stores.map((store) => (
              <tr key={store}>
                <th scope="row">{store}</th>
                {looks.map((look) => {
                  const count = look.data!.found[store] ?? 0;
                  return (
                    <td key={look.id} className={count ? "held" : "clean"}>
                      {count}
                    </td>
                  );
                })}
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <p className="muted">Data found before a deletion has finished is expected. Kafka is a log of old events.</p>
    </section>
  );
}

function FailureDetail({ run, finding }: { run: string; finding: Finding }) {
  return (
    <>
      <p>
        <a href={`#/runs/${run}`}>← Back to the run</a>
      </p>
      <h1>
        Rule {finding.rule}: {finding.title}
      </h1>
      <p>
        {finding.usersAffected} users affected
        {finding.store !== "-" && (
          <>
            , in <strong>{finding.store}</strong>
          </>
        )}
        .
      </p>
      <section className="card">
        <h2>Likely cause</h2>
        <p>{finding.cause}</p>
        <h2>Suggested fix</h2>
        <p>{finding.fix}</p>
      </section>
      <section className="card">
        <h2>Where it was found</h2>
        <div className="scroll">
          <table>
            <thead>
              <tr>
                <th>User</th>
                <th>Record</th>
                <th>Seen</th>
              </tr>
            </thead>
            <tbody>
              {finding.examples.map((example) => (
                <tr key={example.subject}>
                  <td>
                    <code>{example.subject}</code>
                  </td>
                  <td>{example.record}</td>
                  <td>{example.when}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <p className="muted">IDs are hashed and values are removed before anything leaves the runner.</p>
      </section>
    </>
  );
}

export function RunView({ workspace, id, finding }: { workspace: Workspace; id: string; finding?: string }) {
  const path = `/api/workspaces/${workspace.id}/runs/${id}`;
  const { run, events, lost } = useLiveRun(path);
  // Findings arrive with the result, so ask again when the state changes.
  const detail = useResource<{ run: Run; findings: Finding[] }>(`${path}?state=${run?.state ?? ""}`);
  const scenarios = useResource<Scenario[]>("/api/scenarios");
  const cancel = useAction();
  const report = useAction();

  if (detail.error && !run) {
    return <Problem message={detail.error} />;
  }
  if (!run) {
    return <p className="loading">Loading…</p>;
  }
  const findings = detail.data?.findings ?? [];
  const chosen = finding ? findings.find((f) => `${f.rule}-${f.store}` === finding) : undefined;
  if (chosen) {
    return <FailureDetail run={id} finding={chosen} />;
  }
  const result = run.result;
  const faults = run.state === "RUNNING" ? activeFaults(events, run.attempt) : [];
  const unfinished = run.state === "QUEUED" || run.state === "RUNNING";

  return (
    <>
      <p>
        <a href={`#/env/${run.environmentId}`}>← Environment</a>
      </p>
      <h1>
        Scenario {run.scenario} <State state={run.state} />
      </h1>
      <p>
        {scenarios.data?.find((s) => s.number === run.scenario)?.title}
        <br />
        <span className="muted">
          {run.mode} mode, seed {run.seed}, deleting {run.deletes} of {run.users} users
          {run.disabledGuards && `, without ${run.disabledGuards}`} · queued {time(run.createdAt)}
        </span>
      </p>
      {lost && <p className="notice">The live connection dropped; reconnecting…</p>}
      {faults.length > 0 && (
        <p className="faults" role="status">
          Fault active: {faults.join("; ")}
        </p>
      )}
      {unfinished && workspace.role !== "AUDITOR" && (
        <button className="quiet" disabled={cancel.busy} onClick={() => cancel.run(() => post(`${path}/cancel`))}>
          Cancel run
        </button>
      )}
      <Problem message={cancel.error} />

      {run.state === "INVALID" && (
        <p className="notice">
          This run proves nothing either way, and is not a pass. {result?.invalidReason}
        </p>
      )}
      {result && (run.state === "PASSED" || run.state === "BROKEN") && (
        <section className="card">
          <h2>Result</h2>
          <dl className="numbers">
            <div>
              <dt>Came back to a live store</dt>
              <dd className={result.cameBack ? "bad" : ""}>{result.cameBack}</dd>
            </div>
            <div>
              <dt>Left behind, never complete</dt>
              <dd className={result.leftBehind ? "bad" : ""}>{result.leftBehind}</dd>
            </div>
            <div>
              <dt>Still readable in Kafka</dt>
              <dd className={result.keptInLog ? "bad" : ""}>{result.keptInLog}</dd>
            </div>
            <div>
              <dt>Kept in the backup</dt>
              <dd>{result.keptInBackup}</dd>
            </div>
            {!!result.held && (
              <>
                <div>
                  <dt>Kept under a legal hold</dt>
                  <dd>{result.held}</dd>
                </div>
                <div>
                  <dt>Lost data despite the hold</dt>
                  <dd className={result.heldAndLost ? "bad" : ""}>{result.heldAndLost}</dd>
                </div>
              </>
            )}
          </dl>
          {findings.length === 0 ? (
            <p>No rule was broken.{run.scenario < 10 && " Rule 4, legal holds, is tested by scenario 10."}</p>
          ) : (
            <div className="scroll">
              <table>
                <thead>
                  <tr>
                    <th>Broken rule</th>
                    <th>Store</th>
                    <th>Users</th>
                    <th>Likely cause</th>
                  </tr>
                </thead>
                <tbody>
                  {findings.map((f) => (
                    <tr key={`${f.rule}-${f.store}`}>
                      <td>
                        <a href={`#/runs/${id}/${f.rule}-${f.store}`}>
                          {f.rule}. {f.title}
                        </a>
                      </td>
                      <td>{f.store === "-" ? "" : f.store}</td>
                      <td>{f.usersAffected}</td>
                      <td>{f.cause}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </section>
      )}

      {["PASSED", "BROKEN", "INVALID"].includes(run.state) && workspace.role !== "AUDITOR" && (
        <button
          className="quiet"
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
      <Problem message={report.error} />

      <StoreStates events={events.filter((e) => e.attempt === run.attempt)} />
      <section className="card">
        <h2>Timeline</h2>
        <Timeline events={events} />
      </section>
    </>
  );
}
