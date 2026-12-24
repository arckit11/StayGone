import { useState, type FormEvent, type ReactNode } from "react";
import { post, type Report, type ReportSummary, type SignedReport, type Workspace } from "../api";
import { useAction, useResource } from "../hooks";
import { modeName, scenarioName } from "../scenarios";
import { date, Head, hour, list, plural, Problem, Result, storeName } from "../ui";

export function Reports({ workspace, id }: { workspace: Workspace; id?: string }) {
  const base = `/api/workspaces/${workspace.id}/reports`;
  const reports = useResource<ReportSummary[]>(base);
  const shown = id ?? reports.data?.[0]?.id;

  return (
    <>
      <Head title="Reports">
        Each report is signed, so anyone you share it with can <a href="#/verify">check that it hasn’t been changed</a>.
      </Head>
      <Problem message={reports.error} />
      {reports.data?.length === 0 && (
        <p className="muted">
          None yet. Make one from a finished run on the <a href="#/live">Live run</a> screen.
        </p>
      )}
      {shown && (
        <div className="reports">
          <div>
            <h2>All reports</h2>
            <ul className="report-list">
              {reports.data?.map((r) => (
                <li key={r.id}>
                  <a href={`#/reports/${r.id}`} aria-current={r.id === shown}>
                    <span>
                      {r.app}, run {r.runNumber}
                      <small>{date(r.createdAt)}</small>
                    </span>
                    <Result state={r.state} />
                  </a>
                </li>
              ))}
            </ul>
          </div>
          <Signed key={shown} path={`${base}/${shown}`} id={shown} />
        </div>
      )}
    </>
  );
}

function Signed({ path, id }: { path: string; id: string }) {
  const signed = useResource<SignedReport>(path);
  const check = useAction();
  const [valid, setValid] = useState<boolean>();
  if (!signed.data) {
    return signed.error ? <Problem message={signed.error} /> : <p className="loading">Loading…</p>;
  }
  const { report, signature, publicKey } = signed.data;
  const file = URL.createObjectURL(new Blob([JSON.stringify(signed.data, null, 2)], { type: "application/json" }));

  return (
    <div>
      <ReportBody report={JSON.parse(report) as Report}>
        <div className="panel signature">
          <div>
            <strong>Signed by the StayGone server</strong>
            <code>Ed25519 key …{publicKey.slice(-20)}</code>
          </div>
          <button
            className="quiet"
            disabled={check.busy}
            onClick={() =>
              check.run(async () => {
                setValid((await post<{ valid: boolean }>("/api/public/verify", { report, signature })).valid);
              })
            }
          >
            Verify signature
          </button>
        </div>
        <Problem message={check.error} />
        {valid !== undefined && (
          <p className={valid ? "" : "bad"} role="status">
            {valid ? "Valid: this server signed exactly this report." : "Not valid: the report has been altered."}
          </p>
        )}
      </ReportBody>
      <p>
        <a href={file} download={`report-${id}.json`}>
          Download the signed report
        </a>
      </p>
    </div>
  );
}

function ReportBody({ report, children }: { report: Report; children?: ReactNode }) {
  const { checked, findings, results } = report;
  const rules = new Set(findings.map((f) => f.rule)).size;
  const stores = checked.stores ?? [];
  const failed = [...new Set(findings.map((f) => f.store).filter((s) => s !== "-"))];
  const clean = stores.filter((s) => !failed.includes(s) && s !== "kafka");
  const changed = Math.max(0, ...findings.filter((f) => f.rule === 3).map((f) => f.usersAffected));
  const invalid = report.outcome !== "PASSED" && report.outcome !== "BROKEN";

  return (
    <div className="paper">
      <div className="paper-head">
        <div>
          <h2>Deletion test report: {report.app}</h2>
          <div className="muted">
            {report.runNumber ? `Run ${report.runNumber}, ` : ""}
            {date(report.generatedAt)}, {hour(report.generatedAt)}, {report.environment}
          </div>
        </div>
        <Result state={report.outcome} cameBack={Number(results.cameBack ?? 0)} />
      </div>
      <dl>
        <div>
          <dt>Result</dt>
          <dd>
            {invalid
              ? `Nothing is shown either way: ${results.invalidReason ?? "the run was not valid"}.`
              : rules === 0
                ? "No rule was broken."
                : `${rules} of five rules broken.`}
            {findings.map((f) => (
              <div key={`${f.rule}-${f.store}`}>
                Rule {f.rule}, {f.title}: {plural(f.usersAffected, "user")}
                {f.store !== "-" && ` in ${storeName(f.store)}`}.
              </div>
            ))}
          </dd>
        </div>
        <div>
          <dt>Tested</dt>
          <dd>
            {checked.erased} of {checked.fakeUsers} fake users deleted. Scenario:{" "}
            {scenarioName(Number.parseInt(checked.scenario)).toLowerCase()}.{" "}
            {modeName(checked.mode)} deletion, seed {checked.seed}. Window: {checked.window}.
            {checked.guardsSwitchedOff && ` Guards switched off: ${checked.guardsSwitchedOff}.`}
          </dd>
        </div>
        <div>
          <dt>Erased</dt>
          <dd>
            {invalid
              ? "Nothing is claimed."
              : [
                  clean.length ? `No failure found in ${list(clean.map(storeName))}.` : "",
                  failed.length ? `Deletion failed in ${list(failed.map(storeName))}.` : "",
                ]
                  .filter(Boolean)
                  .join(" ") || "No store was reported."}
          </dd>
        </div>
        <div>
          <dt>Kept, with reason</dt>
          <dd>{report.kept.length ? report.kept.map((k) => <div key={k}>{k}</div>) : "Nothing that the run knows of."}</dd>
        </div>
        <div>
          <dt>Other users</dt>
          <dd>
            {invalid
              ? "Nothing is claimed."
              : changed
                ? `${plural(changed, "user")} who had not asked to be deleted lost or changed data.`
                : `All ${checked.fakeUsers - checked.erased} unchanged.`}
          </dd>
        </div>
        <div>
          <dt>Not covered</dt>
          <dd>
            {report.notCovered.map((n) => (
              <div key={n}>{n}</div>
            ))}
          </dd>
        </div>
      </dl>
      <p>This is a technical test result. It is not a legal certificate.</p>
      {children}
    </div>
  );
}

/** Open to anyone: is this exactly what the server signed? */
export function Verify() {
  const [text, setText] = useState("");
  const [result, setResult] = useState<{ valid: boolean; report?: Report }>();
  const check = useAction();

  function verify(event: FormEvent) {
    event.preventDefault();
    setResult(undefined);
    void check.run(async () => {
      let file: SignedReport;
      try {
        file = JSON.parse(text);
      } catch {
        throw new Error("That is not a downloaded report file");
      }
      const { valid } = await post<{ valid: boolean }>("/api/public/verify", {
        report: file.report,
        signature: file.signature,
      });
      setResult({ valid, report: valid ? (JSON.parse(file.report) as Report) : undefined });
    });
  }

  return (
    <>
      <h1>Check a report</h1>
      <form className="panel stack" onSubmit={verify}>
        <label>
          Downloaded report file
          <input
            type="file"
            accept=".json,application/json"
            onChange={(e) => {
              setResult(undefined);
              void e.target.files?.[0]?.text().then(setText);
            }}
          />
        </label>
        <label>
          Or paste it
          <textarea rows={8} value={text} onChange={(e) => setText(e.target.value)} required />
        </label>
        <Problem message={check.error} />
        <button disabled={check.busy}>Check signature</button>
      </form>
      {result && (
        <p className={result.valid ? "" : "bad"} role="status">
          {result.valid
            ? "Valid: this server signed exactly this report, and it has not been altered."
            : "Not valid: this server did not sign this text, or it has been altered."}
        </p>
      )}
      {result?.report && <ReportBody report={result.report} />}
    </>
  );
}
