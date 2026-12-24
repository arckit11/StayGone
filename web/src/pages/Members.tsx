import type { FormEvent } from "react";
import { post, remove, type Member, type Workspace } from "../api";
import { useAction, useResource } from "../hooks";
import { Problem } from "../ui";

export function Members({ workspace }: { workspace: Workspace }) {
  const base = `/api/workspaces/${workspace.id}/members`;
  const members = useResource<Member[]>(base);
  const action = useAction();
  const owner = workspace.role === "OWNER";

  function add(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = event.currentTarget;
    void action.run(async () => {
      await post(base, Object.fromEntries(new FormData(form)));
      form.reset();
      await members.reload();
    });
  }

  return (
    <>
      <section className="card">
        <h2>Members</h2>
        <p className="muted">Owners manage access, engineers run tests, auditors read results and reports.</p>
        <Problem message={members.error ?? action.error} />
        <div className="scroll">
          <table>
            <thead>
              <tr>
                <th>Email</th>
                <th>Role</th>
                {owner && <th />}
              </tr>
            </thead>
            <tbody>
              {members.data?.map((m) => (
                <tr key={m.accountId}>
                  <td>{m.email}</td>
                  <td>{m.role.toLowerCase()}</td>
                  {owner && (
                    <td>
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
        {owner && (
          <form className="row" onSubmit={add}>
            <input name="email" type="email" aria-label="Member's email" placeholder="Email of someone signed up" required />
            <select name="role" aria-label="Role">
              <option value="ENGINEER">engineer</option>
              <option value="AUDITOR">auditor</option>
              <option value="OWNER">owner</option>
            </select>
            <button>Add member</button>
          </form>
        )}
      </section>
    </>
  );
}
