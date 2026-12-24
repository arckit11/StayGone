import { post, type MappedField } from "../api";
import { useAction, useResource } from "../hooks";
import { Problem } from "../ui";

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

  const waiting = fields.data?.filter((f) => f.status === "suggested").length ?? 0;

  return (
    <section className="card">
      <h2>Data map</h2>
      <Problem message={fields.error ?? decide.error} />
      {fields.data?.length === 0 && (
        <p className="muted">
          No suggestions yet. Run <code>./pod map --send</code> beside your stores.
        </p>
      )}
      {!!fields.data?.length && (
        <>
          <p className="muted">
            {waiting} of {fields.data.length} waiting for a decision. The assistant misses fields, so this list is a
            start and not the whole map. Only names are sent here, never values.
          </p>
          <div className="scroll">
            <table className="data-map">
              <thead>
                <tr>
                  <th>Store</th>
                  <th>Table or collection</th>
                  <th>Field</th>
                  <th>Kind</th>
                  <th>Suggested by</th>
                  <th>Decision</th>
                </tr>
              </thead>
              <tbody>
                {fields.data.map((f) => (
                  <tr key={`${f.store} ${f.type} ${f.field}`}>
                    <td>{f.store}</td>
                    <td>{f.type}</td>
                    <td>
                      <code>{f.field}</code>
                    </td>
                    <td>{f.category}</td>
                    <td>{f.source}</td>
                    <td>
                      {f.status !== "suggested" ? (
                        f.status
                      ) : mayDecide ? (
                        <span className="row">
                          <button className="quiet" disabled={decide.busy} onClick={() => choose(f, "confirmed")}>
                            Confirm
                          </button>
                          <button className="quiet" disabled={decide.busy} onClick={() => choose(f, "rejected")}>
                            Reject
                          </button>
                        </span>
                      ) : (
                        <span className="muted">waiting</span>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </>
      )}
    </section>
  );
}
