import { useState } from "react";
import { post, type Finding, type ModeCount, type RunDetail, type RunEvent, type Summary, type Workspace } from "../api";
import { failureTitle, RULES } from "../failures";
import { useAction, useResource } from "../hooks";
import { fixCode, MODES, SCENARIOS } from "../scenarios";
import { story, type Story } from "../timeline";
import { Head, list, plural, Problem, storeName } from "../ui";

export function Failures({ workspace, run, finding }: { workspace: Workspace; run?: string; finding?: string }) {
  const base = `/api/workspaces/${workspace.id}`;
  const summary = useResource<Summary>(`${base}/overview`, 10_000);
  const shown = run ?? summary.data?.failures[0]?.runId;

  return (
    <>
      {shown ? (
        <Failure key={shown} workspace={workspace} run={shown} finding={finding} />
      ) : summary.data ? (
        <Head title="No open failures" actions={<a className="button" href="#/scenarios">Choose scenarios</a>}>
          The latest run of every scenario kept the rules. A pass covers the stores, faults and time that were tested,
          and no more.
        </Head>
      ) : (
        <Problem message={summary.error} />
      )}
      {!!summary.data?.failures.length && (
        <>
          <h2>Open failures</h2>
          <div className="scroll">
            <table className="open-failures">
              <thead>
                <tr>
                  <th>Failure</th>
                  <th>App</th>
                  <th>Deletion</th>
                  <th>Seen in</th>
                </tr>
              </thead>
              <tbody>
                {summary.data.failures.map((f) => (
                  <tr key={`${f.runId}-${f.rule}`}>
                    <td>
                      <a href={`#/failures/${f.runId}/${f.rule}`}>{failureTitle(f.scenario, f.rule, f.stores)}</a>
                    </td>
                    <td>{f.app}</td>
                    <td>{MODES[f.mode]?.[0] ?? f.mode}</td>
                    <td>
                      {f.brokenRuns} of {plural(f.runs, "run")}
                    </td>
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

/** One broken rule of a run, in all the stores it was broken in. */
function Failure({ workspace, run: id, finding }: { workspace: Workspace; run: string; finding?: string }) {
  const base = `/api/workspaces/${workspace.id}`;
  const detail = useResource<RunDetail>(`${base}/runs/${id}`);
  const events = useResource<RunEvent[]>(`${base}/runs/${id}/events`);
  const action = useAction();

  if (!detail.data) {
    return detail.error ? <Problem message={detail.error} /> : <p className="loading">Loading…</p>;
  }
  const { run, findings, app, environment } = detail.data;
  if (findings.length === 0) {
    return (
      <Head title="This run broke no rule" actions={<a className="button quiet" href={`#/live/${id}`}>See the run</a>}>
        {app}, run {run.number}.
      </Head>
    );
  }
  // Data coming back is the worst of it, so it leads unless another rule was asked for.
  const rules = [...new Set(findings.map((f) => f.rule))].sort((a, b) => Number(b === 2) - Number(a === 2) || a - b);
  const rule = rules.find((r) => r === Number(finding?.split("-")[0])) ?? rules[0];
  const broken = findings.filter((f) => f.rule === rule).sort((a, b) => b.usersAffected - a.usersAffected);
  const stores = broken.map((f) => f.store);
  const affected = Math.max(...broken.map((f) => f.usersAffected));
  const drawn = events.data && story(run, events.data);
  const code = fixCode(run.scenario);
  const mayEdit = workspace.role !== "AUDITOR";

  return (
    <>
      <Head
        title={failureTitle(run.scenario, rule, stores)}
        actions={
          <>
            {mayEdit && run.environmentId && (
              <button
                disabled={action.busy}
                onClick={() =>
                  action.run(async () => {
                    const made = await post<{ id: string }>(`${base}/runs`, {
                      environmentId: run.environmentId,
                      scenario: run.scenario,
                      mode: run.mode,
                      seed: run.seed,
                      users: run.users,
                      deletes: run.deletes,
                      disabledGuards: run.disabledGuards,
                    });
                    window.location.hash = `#/live/${made.id}`;
                  })
                }
              >
                Replay this run
              </button>
            )}
            {mayEdit && (
              <button
                className="quiet"
                disabled={action.busy}
                onClick={() =>
                  action.run(async () => {
                    const made = await post<{ id: string }>(`${base}/runs/${id}/report`);
                    window.location.hash = `#/reports/${made.id}`;
                  })
                }
              >
                Share report
              </button>
            )}
          </>
        }
      >
        Broken rule: {RULES[rule].toLowerCase()}. Found in {app}, run {run.number} ({environment}), for {affected} of{" "}
        {run.deletes} deleted users.
      </Head>
      <Problem message={action.error ?? events.error} />
      {rules.length > 1 && (
        <p>
          Also broken in this run:{" "}
          {rules
            .filter((r) => r !== rule)
            .map((r) => (
              <a key={r} href={`#/failures/${id}/${r}`} style={{ marginRight: "1rem" }}>
                {RULES[r]}
              </a>
            ))}
        </p>
      )}

      {drawn && <Returned drawn={drawn} scenario={run.scenario} rule={rule} broken={broken} />}

      <div className="split">
        <div>
          <h2>Suggested fix</h2>
          {[...new Set(broken.map((f) => f.fix))].map((fix) => (
            <p key={fix}>{fix}</p>
          ))}
          {code && (
            <>
              <pre className="block">{code}</pre>
              <p className="muted">
                From the guard library. Put your own write and delete inside, and check the names against your code.
              </p>
            </>
          )}
        </div>
        <Holds base={base} run={id} rule={rule} connected={run.mode === "connected"} />
      </div>

      <h2>Evidence</h2>
      <div className="scroll">
        <table className="evidence">
          <thead>
            <tr>
              <th>Record</th>
              <th>User (hashed)</th>
              <th>Before deletion</th>
              <th>{rule === 2 ? "After deletion" : "Seen"}</th>
              <th>{rule === 2 ? "Seen again" : "Result"}</th>
            </tr>
          </thead>
          <tbody>
            {broken.flatMap((f) =>
              f.examples.map((example) => (
                <tr key={`${f.store}-${example.subject}`}>
                  <td>
                    {example.record}
                    {f.store !== "-" && `, ${storeName(f.store)}`}
                  </td>
                  <td>
                    <code>{example.subject}</code>
                  </td>
                  {/* A run is valid only if every user was found in every store before deleting. */}
                  <td>Found</td>
                  <td>{rule === 2 ? "Not found" : seen(example.when)}</td>
                  <td>
                    <span className="badge badge-bad">
                      {rule === 2 ? "Found again" : rule === 1 ? "Still there" : rule === 5 ? "Unfinished" : "Changed"}
                    </span>{" "}
                    {rule === 2 && <span className="muted">{seen(example.when)}</span>}
                  </td>
                </tr>
              )),
            )}
          </tbody>
        </table>
      </div>
      <p className="muted">IDs are hashed and values are removed before anything leaves the runner.</p>
    </>
  );
}

const READINGS: Record<string, string> = {
  "while finishing": "while deletions were finishing",
  "all finished": "once every deletion had finished",
  "time limit": "when the runner stopped waiting",
  end: "at the end of the run",
};

/** Which of the runner's readings it was, in words. */
const seen = (when: string) => READINGS[when] ?? when;

/** The order things happened in, one card each. */
function Returned({ drawn, scenario, rule, broken }: { drawn: Story; scenario: number; rule: number; broken: Finding[] }) {
  const cards: { at?: number; title: string; text: string; look?: string }[] = [];
  const names = broken.map((f) => storeName(f.store));
  if (drawn.deletedAt !== undefined) {
    const clean = drawn.rows
      .filter((r) => r.segments.some((s) => s.kind === "gone" && s.from <= drawn.deletedAt!))
      .map((r) => r.store);
    cards.push({
      at: drawn.deletedAt,
      title: "Your app reported the users deleted",
      text: clean.length ? `${list(clean)} held nothing of them by then.` : "The runner then looked in every store.",
    });
  }
  if (drawn.faultAt !== undefined) {
    cards.push({
      at: drawn.faultAt,
      title: SCENARIOS[scenario]?.moment ?? "The fault",
      text: SCENARIOS[scenario]?.detail ?? "",
    });
  }
  cards.sort((a, b) => a.at! - b.at!);
  cards.push({ title: "Likely cause", text: broken[0].cause, look: "step-cause" });
  const back = drawn.rows
    .filter((r) => names.includes(r.store))
    .flatMap((r) => r.segments.filter((s) => s.kind === "back"))
    .sort((a, b) => a.from - b.from)[0];
  if (back && rule === 2) {
    cards.push({
      at: back.from,
      title: `${list(names)} held their data again`,
      text: "From this moment your app could serve it again.",
      look: "step-back",
    });
  } else if (back && rule === 1) {
    cards.push({
      at: back.from,
      title: `${list(names)} still held their data`,
      text: "The app had already called the deletion complete.",
      look: "step-back",
    });
  }

  return (
    <>
      <h2>How it happened</h2>
      <div className="story">
        {cards.map((card) => (
          <div key={card.title} className={`step ${card.look ?? ""}`}>
            {card.at !== undefined && <time>{card.at.toFixed(1)} s</time>}
            <h3>{card.title}</h3>
            <p>{card.text}</p>
          </div>
        ))}
      </div>
    </>
  );
}

const MEANS: Record<string, string> = {
  normal: "One delete per store, with nothing to stop a late write.",
  retrying: "Each delete is saved and retried until it works, but nothing stops a later write.",
  guarded: "Writes check a ledger of erased users, so a late one is refused or undone.",
  connected: "Your app’s own deletion, as it is today.",
};

/** The same scenario in the same environment, counted by run in each mode. */
function Holds({ base, run, rule, connected }: { base: string; run: string; rule: number; connected: boolean }) {
  const counts = useResource<ModeCount[]>(`${base}/runs/${run}/modes`, 10_000);
  const [picked, setPicked] = useState<string>();
  const modes = connected ? ["connected"] : ["normal", "retrying", "guarded"];
  const mode = picked ?? (counts.data?.some((c) => c.mode === modes[0]) ? modes[0] : counts.data?.[0]?.mode) ?? modes[0];
  const count = counts.data?.find((c) => c.mode === mode);
  const hits = count ? (rule === 2 ? count.broughtBack : count.broken) : 0;
  const squares = count ? Math.min(count.runs, 100) : 0;
  const red = count ? Math.ceil((hits * squares) / count.runs) : 0;

  return (
    <div>
      <h2>Does the fix hold?</h2>
      {!connected && (
        <div className="tabs">
          {modes.map((m) => (
            <button key={m} type="button" aria-pressed={m === mode} onClick={() => setPicked(m)}>
              {MODES[m][0]}
            </button>
          ))}
        </div>
      )}
      <Problem message={counts.error} />
      {count ? (
        <>
          <div className="count">
            <span className={hits ? "big bad" : "big zero"}>{hits}</span> of {plural(count.runs, "run")}{" "}
            {rule === 2 ? "brought data back" : "broke a rule"}
          </div>
          <div className="squares" aria-hidden="true">
            {[...Array(squares).keys()].map((i) => (
              <i key={i} className={i < red ? "hit" : ""} />
            ))}
          </div>
          <p>{MEANS[mode]}</p>
          {count.runs < 10 && (
            <p className="muted">
              {plural(count.runs, "run")} is little to go on. Repeat with more seeds before trusting it.
            </p>
          )}
        </>
      ) : (
        <p className="muted" style={{ marginTop: "0.8rem" }}>
          No finished run of this scenario in this mode yet. <a href="#/scenarios">Run it</a> to compare.
        </p>
      )}
    </div>
  );
}
