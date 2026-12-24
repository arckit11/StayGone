import type { RunState } from "./api";

export function Problem({ message }: { message?: string }) {
  return message ? (
    <p className="problem" role="alert">
      {message}
    </p>
  ) : null;
}

export function State({ state }: { state: RunState }) {
  return <span className={`state state-${state.toLowerCase()}`}>{state.toLowerCase()}</span>;
}

export function time(iso: string) {
  return new Date(iso).toLocaleString();
}
