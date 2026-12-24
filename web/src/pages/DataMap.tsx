import { post, type MappedField } from "../api";
import { useAction, useResource } from "../hooks";
import { Problem, storeName } from "../ui";

const KINDS: Record<string, string> = {
  email: "an email address",
  phone: "a phone number",
  name: "a person’s name",
};

/** The fields a runner suggested hold personal data, each waiting for a person to agree or not. */
export function DataMap({ path, mayDecide }: { path: string; mayDecide: boolean }) {
  const fields = useResource<MappedField[]>(path, 5000);
  const decide = useAction();

  function choose(field: MappedField, status: "confirmed" | "rejected") {
    void decide.run(async () => {
      await post(path, { store: field.store, type: field.type, field: field.field, status });
      await fields.reload();
    });
  }

  const waiting = fields.data?.filter((f) => f.status === "suggested") ?? [];
  const decided = fields.data?.filter((f) => f.status !== "suggested") ?? [];
  const name = (f: MappedField) => `${f.type}.${f.field}`;
  const reason = (f: MappedField) =>
    `${storeName(f.store)}. ${f.source === "model" ? "The model" : "The rules"} take it for ` +
    `${KINDS[f.category] ?? f.category}.`;

  return (
    <>
      <h2>Where personal data may be</h2>
      <Problem message={fields.error ?? decide.error} />
      {fields.data?.length === 0 ? (
        <p className="muted">
          No suggestions yet. Run <code>./pod map --send</code> beside your stores.
        </p>
      ) : (
        <p className="muted">
          Suggested by the mapping assistant, which misses fields. {waiting.length} left to decide. Only names are
          sent here, never values.
        </p>
      )}
      {waiting.length > 0 && (
        <table className="plain data-map">
          <tbody>
            {waiting.map((f) => (
              <tr key={`${f.store} ${name(f)}`}>
                <td>
                  <code>{name(f)}</code>
                  <div className="muted">{reason(f)}</div>
                </td>
                <td>
                  {mayDecide && (
                    <div className="actions" style={{ justifyContent: "flex-end" }}>
                      <button className="quiet" disabled={decide.busy} onClick={() => choose(f, "confirmed")}>
                        Personal data
                      </button>
                      <button className="quiet" disabled={decide.busy} onClick={() => choose(f, "rejected")}>
                        Not personal
                      </button>
                    </div>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {decided.length > 0 && (
        <details>
          <summary>{decided.length} decided</summary>
          <table className="data-map decided">
            <tbody>
              {decided.map((f) => (
                <tr key={`${f.store} ${name(f)}`}>
                  <td>
                    <code>{name(f)}</code>
                  </td>
                  <td>{storeName(f.store)}</td>
                  <td>{f.status === "confirmed" ? "Personal data" : "Not personal"}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </details>
      )}
    </>
  );
}
