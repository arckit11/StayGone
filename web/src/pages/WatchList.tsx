import type { Watch } from "../api";
import { useResource } from "../hooks";
import { Problem, time } from "../ui";

/** The erased users a runner keeps rechecking. The server knows them only by a keyed hash. */
export function WatchList({ path, explain }: { path: string; explain: boolean }) {
  const watch = useResource<Watch>(path, 5000);
  const users = watch.data?.users ?? 0;
  if (!explain && users === 0) {
    return null;
  }

  return (
    <section className="card">
      <h2>Watch</h2>
      <Problem message={watch.error} />
      {users === 0 ? (
        <>
          <p className="muted">
            No erased users are being rechecked. On the machine beside your stores, list those already erased and
            look for them regularly:
          </p>
          <pre>
            ./pod watch add --app pod.yaml --from erased.csv{"\n"}./pod watch run --app pod.yaml --every 3600 --send
          </pre>
        </>
      ) : (
        <>
          <p>
            {users} erased {users === 1 ? "user" : "users"} rechecked,{" "}
            <strong className={watch.data!.returned ? "bad" : ""}>{watch.data!.returned} found again</strong>.
          </p>
          <div className="scroll">
            <table className="watch">
              <thead>
                <tr>
                  <th>User (hashed)</th>
                  <th>Store</th>
                  <th>Now</th>
                  <th>Last checked</th>
                  <th>First found again</th>
                </tr>
              </thead>
              <tbody>
                {watch.data!.results.map((r) => (
                  <tr key={`${r.subject}-${r.store}`}>
                    <td>
                      <code>{r.subject}</code>
                    </td>
                    <td>{r.store}</td>
                    <td className={r.state === "RETURNED" ? "held" : ""}>
                      {r.state === "UNKNOWN" ? "could not be read" : r.state.toLowerCase()}
                    </td>
                    <td>{time(r.checkedAt)}</td>
                    <td>{r.returnedAt ? time(r.returnedAt) : ""}</td>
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
