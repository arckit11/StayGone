import { useCallback, useEffect, useState } from "react";
import { ApiError, get, post, type Me, type Workspace } from "./api";
import { useRoute } from "./hooks";
import { Failures } from "./pages/Failures";
import { Live } from "./pages/Live";
import { Overview } from "./pages/Overview";
import { Reports, Verify } from "./pages/Reports";
import { Scenarios } from "./pages/Scenarios";
import { Settings } from "./pages/Settings";
import { Setup } from "./pages/Setup";
import { SignIn } from "./pages/SignIn";
import { Watching } from "./pages/Watch";
import { Brand, Icon, type IconName } from "./ui";

const NAV: [IconName, string, string][] = [
  ["overview", "", "Overview"],
  ["setup", "setup", "App setup"],
  ["scenarios", "scenarios", "Scenarios"],
  ["live", "live", "Live run"],
  ["failures", "failures", "Failures"],
  ["watch", "watch", "Watch"],
  ["reports", "reports", "Reports"],
  ["settings", "settings", "Settings"],
];

// Older addresses, which CI job logs still print.
const ALIASES: Record<string, string> = { env: "setup", runs: "live" };

export function App() {
  const [me, setMe] = useState<Me | null>();
  const [chosen, setChosen] = useState(() => localStorage.getItem("workspace"));
  const [first = "", id, extra] = useRoute();
  const page = ALIASES[first] ?? first;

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
  if (page === "verify") {
    return (
      <main className="alone wide">
        <Brand />
        <Verify />
      </main>
    );
  }
  if (me === undefined) {
    return <p className="alone loading">Loading…</p>;
  }
  if (me === null) {
    return <SignIn onSignedIn={load} />;
  }
  const workspace: Workspace | undefined = me.workspaces.find((w) => w.id === chosen) ?? me.workspaces[0];

  async function signOut() {
    await post("/logout");
    await load();
  }

  function choose(to: string) {
    localStorage.setItem("workspace", to);
    setChosen(to);
    window.location.hash = "#/";
  }

  function screen(workspace: Workspace) {
    const key = `${workspace.id}/${id ?? ""}`;
    switch (page) {
      case "setup":
        return <Setup key={key} workspace={workspace} environment={id} />;
      case "scenarios":
        return <Scenarios key={key} workspace={workspace} environment={id} />;
      case "live":
        // The old address of a finding was under its run.
        return first === "runs" && extra ? (
          <Failures key={key} workspace={workspace} run={id} finding={extra} />
        ) : (
          <Live key={key} workspace={workspace} id={id} />
        );
      case "failures":
        return <Failures key={`${key}/${extra ?? ""}`} workspace={workspace} run={id} finding={extra} />;
      case "watch":
        return <Watching key={workspace.id} workspace={workspace} />;
      case "reports":
        return <Reports key={workspace.id} workspace={workspace} id={id} />;
      case "settings":
        return <Settings key={workspace.id} workspace={workspace} />;
      default:
        return <Overview key={workspace.id} workspace={workspace} />;
    }
  }

  return (
    <div className="shell">
      <aside className="side">
        <Brand />
        <nav>
          {NAV.map(([icon, to, label]) => (
            <a key={to} href={`#/${to}`} aria-current={to === page ? "page" : undefined}>
              <Icon name={icon} />
              {label}
            </a>
          ))}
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
            <div>{workspace?.name} workspace</div>
          )}
          <div>
            {me.email} · {workspace?.role.toLowerCase()}
          </div>
          <button onClick={signOut}>Sign out</button>
        </div>
      </aside>
      <main>{workspace ? screen(workspace) : <p>You are not a member of any workspace.</p>}</main>
    </div>
  );
}
