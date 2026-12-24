import { useState, type FormEvent } from "react";
import { post } from "../api";
import { useAction } from "../hooks";
import { Brand, Problem } from "../ui";

export function SignIn({ onSignedIn }: { onSignedIn: () => Promise<void> }) {
  const [joining, setJoining] = useState(false);
  const { error, busy, run } = useAction();

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const form = Object.fromEntries(new FormData(event.currentTarget));
    void run(async () => {
      await post(joining ? "/api/signup" : "/api/login", form);
      await onSignedIn();
    });
  }

  return (
    <main className="alone">
      <Brand />
      <h1>Does deleted user data come back?</h1>
      <p className="muted">Break a deletion on purpose, then look in every store.</p>
      <form onSubmit={submit} className="panel stack">
        <h2>{joining ? "Create an account" : "Sign in"}</h2>
        <label>
          Email
          <input name="email" type="email" autoComplete="username" required />
        </label>
        <label>
          Password
          <input
            name="password"
            type="password"
            minLength={joining ? 10 : undefined}
            autoComplete={joining ? "new-password" : "current-password"}
            required
          />
        </label>
        {joining && (
          <label>
            Workspace name
            <input name="workspace" placeholder="My team" />
          </label>
        )}
        <Problem message={error} />
        <button disabled={busy}>{joining ? "Create account" : "Sign in"}</button>
        <button type="button" className="quiet" onClick={() => setJoining(!joining)}>
          {joining ? "I already have an account" : "Create an account"}
        </button>
      </form>
    </main>
  );
}
