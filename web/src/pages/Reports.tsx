import { useState, type FormEvent } from "react";
import { post, type Report, type ReportSummary, type SignedReport, type Workspace } from "../api";
import { useAction, useResource } from "../hooks";
import { Problem, State, time } from "../ui";

export function Reports({ workspace }: { workspace: Workspace }) {
  const reports = useResource<ReportSummary[]>(`/api/workspaces/${workspace.id}/reports`);

  return (
    <>
      <h1>Reports</h1>
      <p className="muted">
        A signed record of one test run. Anyone can <a href="#/verify">check a report's signature</a>.
      </p>
      <Problem message={reports.error} />
      {reports.data?.length === 0 && <p className="muted">None yet. Make one from a finished run.</p>}
      {!!reports.data?.length && (
        <section className="card">
          <div className="scroll">
            <table>
              <thead>
                <tr>
                  <th>Made</th>
                  <th>Scenario</th>
                  <th>Mode</th>
                  <th>Outcome</th>
                </tr>
              </thead>
              <tbody>
                {reports.data.map((r) => (
                  <tr key={r.id}>
                    <td>
                      <a href={`#/reports/${r.id}`}>{time(r.createdAt)}</a>
                    </td>
                    <td>{r.scenario}</td>
                    <td>{r.mode}</td>
                    <td>
                      <State state={r.state} />
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </section>
      )}
    </>
  );
}

export function ReportView({ workspace, id }: { workspace: Workspace; id: string }) {
  const signed = useResource<SignedReport>(`/api/workspaces/${workspace.id}/reports/${id}`);
  if (!signed.data) {
    return signed.error ? <Problem message={signed.error} /> : <p className="loading">Loading…</p>;
  }
  const file = URL.createObjectURL(new Blob([JSON.stringify(signed.data, null, 2)], { type: "application/json" }));

  return (
    <>
      <p>
        <a href="#/reports">← Reports</a>
      </p>
      <ReportBody report={JSON.parse(signed.data.report) as Report} />
      <p>
        <a href={file} download={`report-${id}.json`}>
          Download the signed report
        </a>{" "}
        · <a href="#/verify">Check a signature</a>
      </p>
    </>
  );
}

function ReportBody({ report }: { report: Report }) {
  return (
    <section className="card">
      <h2>
        {report.app} / {report.environment} <State state={report.outcome} />
      </h2>
      <p className="muted">
        Made {time(report.generatedAt)} · run {report.runId}
      </p>
      <h2>What was checked</h2>
      <p>
        Scenario {report.checked.scenario}, {report.checked.mode} mode, seed {report.checked.seed}:{" "}
        {report.checked.erased} of {report.checked.fakeUsers} fake users erased.
        {report.checked.guardsSwitchedOff && ` Guards switched off: ${report.checked.guardsSwitchedOff}.`}
        <br />
        Stores: {report.checked.stores?.join(", ") || "none"}. Window: {report.checked.window}.
      </p>
      <h2>What was found</h2>
      {report.findings.length === 0 ? (
        <p>
          {report.outcome === "PASSED"
            ? "No rule was broken."
            : `Nothing is shown either way: ${report.results.invalidReason ?? "the run was not valid"}.`}
        </p>
      ) : (
        <ul>
          {report.findings.map((f) => (
            <li key={`${f.rule}-${f.store}`}>
              Rule {f.rule}, {f.title}: {f.usersAffected} users
              {f.store !== "-" && ` in ${f.store}`}. {f.likelyCause}
            </li>
          ))}
        </ul>
      )}
      <h2>What was kept</h2>
      {report.kept.length === 0 ? (
        <p>Nothing that the run knows of.</p>
      ) : (
        <ul>
          {report.kept.map((k) => (
            <li key={k}>{k}</li>
          ))}
        </ul>
      )}
      <h2>What was not covered</h2>
      <ul>
        {report.notCovered.map((n) => (
          <li key={n}>{n}</li>
        ))}
      </ul>
    </section>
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
      <form className="card stack" onSubmit={verify}>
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
        <p className={result.valid ? "online" : "bad"} role="status">
          {result.valid
            ? "Valid: this server signed exactly this report, and it has not been altered."
            : "Not valid: this server did not sign this text, or it has been altered."}
        </p>
      )}
      {result?.report && <ReportBody report={result.report} />}
    </>
  );
}
