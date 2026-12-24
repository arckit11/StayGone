import { useCallback, useEffect, useState } from "react";
import { ApiError, get, post, type Me, type Workspace } from "./api";
import { useRoute } from "./hooks";
import { Environment } from "./pages/Environment";
import { Overview } from "./pages/Overview";
import { ReportView, Reports, Verify } from "./pages/Reports";
import { RunView } from "./pages/RunView";
import { Settings } from "./pages/Settings";
import { SignIn } from "./pages/SignIn";

export function App() {
  const [me, setMe] = useState<Me | null>();
  const [chosen, setChosen] = useState(() => localStorage.getItem("workspace"));
  const route = useRoute();

  const load = useCallback(async () => {
    try {
      await get("/api/session"); // sets the CSRF cookie
      setMe(await get<Me>("/api/me"));
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) {
        setMe(null);
      } else {
        throw e;
      }
    }
  }, []);

  useEffect(() => {
    void load();
  }, [load]);

  // Checking a report's signature needs no account.
  if (route[0] === "verify") {
    return (
      <>
        <header>
          <a className="brand" href="#/">
            Proof of deletion
          </a>
        </header>
        <main>
          <Verify />
        </main>
      </>
    );
  }
  if (me === undefined) {
    return <p className="loading">Loading…</p>;
  }
  if (me === null) {
    return <SignIn onSignedIn={load} />;
  }
  const workspace: Workspace | undefined = me.workspaces.find((w) => w.id === chosen) ?? me.workspaces[0];

  async function signOut() {
    await post("/logout");
    await load();
  }

  function choose(id: string) {
    localStorage.setItem("workspace", id);
    setChosen(id);
    window.location.hash = "#/";
  }

  return (
    <>
      <header>
        <a className="brand" href="#/">
          Proof of deletion
        </a>
        <nav>
          <a href="#/">Overview</a>
          <a href="#/reports">Reports</a>
          <a href="#/settings">Settings</a>
        </nav>
        <div className="who">
          {me.workspaces.length > 1 ? (
            <select aria-label="Workspace" value={workspace?.id} onChange={(e) => choose(e.target.value)}>
              {me.workspaces.map((w) => (
                <option key={w.id} value={w.id}>
                  {w.name}
                </option>
              ))}
            </select>
          ) : (
            <span>{workspace?.name}</span>
          )}
          <span className="muted">
            {me.email} · {workspace?.role.toLowerCase()}
          </span>
          <button className="quiet" onClick={signOut}>
            Sign out
          </button>
        </div>
      </header>
      <main>
        {!workspace ? (
          <p>You are not a member of any workspace.</p>
        ) : route[0] === "env" && route[1] ? (
          <Environment key={route[1]} workspace={workspace} id={route[1]} />
        ) : route[0] === "runs" && route[1] ? (
          <RunView key={route[1]} workspace={workspace} id={route[1]} finding={route[2]} />
        ) : route[0] === "reports" && route[1] ? (
          <ReportView key={route[1]} workspace={workspace} id={route[1]} />
        ) : route[0] === "reports" ? (
          <Reports key={workspace.id} workspace={workspace} />
        ) : route[0] === "settings" ? (
          <Settings key={workspace.id} workspace={workspace} />
        ) : (
          <Overview key={workspace.id} workspace={workspace} />
        )}
      </main>
    </>
  );
}
