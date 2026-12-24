import type { ReactNode } from "react";
import type { RunState } from "./api";

export function Problem({ message }: { message?: string }) {
  return message ? (
    <p className="problem" role="alert">
      {message}
    </p>
  ) : null;
}

export function Head({ title, children, actions }: { title: ReactNode; children?: ReactNode; actions?: ReactNode }) {
  return (
    <div className="head">
      <div>
        <h1>{title}</h1>
        {children && <p>{children}</p>}
      </div>
      {actions && <div className="actions">{actions}</div>}
    </div>
  );
}

const RESULTS: Record<RunState, [string, string]> = {
  PASSED: ["Stayed gone", ""],
  BROKEN: ["Came back", "badge-bad"],
  INVALID: ["Proves nothing", "badge-wait"],
  QUEUED: ["Waiting", "badge-wait"],
  RUNNING: ["Running", "badge-kept"],
  CANCELLED: ["Cancelled", "badge-wait"],
  ABANDONED: ["Given up", "badge-wait"],
};

/** A broken run whose users did not come back broke another rule, and says so. */
export const result = (state: RunState, cameBack?: number): [string, string] =>
  state === "BROKEN" && cameBack === 0 ? ["Rule broken", "badge-bad"] : RESULTS[state];

export function Result({ state, cameBack }: { state: RunState; cameBack?: number }) {
  const [text, look] = result(state, cameBack);
  return <span className={`badge ${look}`}>{text}</span>;
}

const NAMES: Record<string, string> = {
  postgres: "PostgreSQL",
  qdrant: "Qdrant",
  redis: "Redis",
  kafka: "Kafka",
  pgvector: "pgvector",
  mongodb: "MongoDB",
  elasticsearch: "Elasticsearch",
  s3: "S3",
  chroma: "Chroma",
  backup: "Backup",
  "guard-db": "Guard database",
  "dead-letter": "Dead letters",
};

/** A connected app's stores are named by its owner, and are shown as written. */
export const storeName = (store: string) => NAMES[store] ?? store;

export const list = (items: string[]) =>
  items.length < 2 ? items.join("") : `${items.slice(0, -1).join(", ")} and ${items.at(-1)}`;

export const plural = (count: number, one: string, many = `${one}s`) =>
  `${count.toLocaleString("en-GB")} ${count === 1 ? one : many}`;

const clock = new Intl.DateTimeFormat("en-GB", { hour: "2-digit", minute: "2-digit" });
const day = new Intl.DateTimeFormat("en-GB", { day: "numeric", month: "short" });
const longDay = new Intl.DateTimeFormat("en-GB", { day: "numeric", month: "short", year: "numeric" });

export const date = (iso: string) => longDay.format(new Date(iso));
export const hour = (iso: string) => clock.format(new Date(iso));

/** "Today, 02:14", "Yesterday, 18:05", "Tonight, 02:00" or "22 Dec, 11:05". */
export function when(iso: string) {
  const at = new Date(iso);
  const days = Math.round((new Date(at).setHours(0, 0, 0, 0) - new Date().setHours(0, 0, 0, 0)) / 86_400_000);
  const name = days === 0 ? "Today" : days === -1 ? "Yesterday" : days === 1 ? "Tomorrow" : day.format(at);
  return `${name}, ${clock.format(at)}`;
}

const ICONS = {
  overview: "M3 8.5 10 3l7 5.5V17H3z",
  setup: "M3 4h14v5H3zM3 11h14v5H3z",
  scenarios: "M3 5h14M3 10h14M3 15h9",
  live: "M2 10h3.5L8 4l4 12 2.5-6H18",
  failures: "M10 3 18 17H2zM10 8v4M10 14.2v.4",
  watch: "M2 10s3-5 8-5 8 5 8 5-3 5-8 5-8-5-8-5zM10 8a2 2 0 1 0 0 4 2 2 0 0 0 0-4z",
  reports: "M5 3h7l3 3v11H5zM8 10h5M8 13h5",
  settings: "M3 6h9M15 6h2M3 14h2M8 14h9M13.5 4v4M6.5 12v4",
};

export type IconName = keyof typeof ICONS;

export function Icon({ name }: { name: IconName }) {
  return (
    <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" strokeWidth="1.6" strokeLinejoin="round" aria-hidden="true">
      <path d={ICONS[name]} />
    </svg>
  );
}

export function Brand() {
  return (
    <a className="brand" href="#/">
      <i />
      <i />
      StayGone
    </a>
  );
}
