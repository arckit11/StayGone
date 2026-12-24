export type Role = "OWNER" | "ENGINEER" | "AUDITOR";

export interface Workspace {
  id: string;
  name: string;
  role: Role;
}

export interface Me {
  email: string;
  workspaces: Workspace[];
}

export interface Runner {
  id: string;
  name: string;
  registered: boolean;
  online: boolean;
  lastSeen: string | null;
  stores: string[];
}

export interface Environment {
  id: string;
  name: string;
  kind: "test" | "production";
  runners: Runner[];
  lastRunState: RunState | null;
  lastRunId: string | null;
  openFailures: number;
  queued: number;
}

export interface AppRecord {
  id: string;
  name: string;
  environments: Environment[];
}

export type RunState = "QUEUED" | "RUNNING" | "PASSED" | "BROKEN" | "INVALID" | "CANCELLED" | "ABANDONED";

export interface Run {
  id: string;
  environmentId: string;
  scenario: number;
  mode: string;
  seed: number;
  users: number;
  deletes: number;
  disabledGuards: string;
  state: RunState;
  attempt: number;
  createdAt: string;
  startedAt: string | null;
  finishedAt: string | null;
  result: {
    cameBack?: number;
    leftBehind?: number;
    keptInLog?: number;
    unfinished?: number;
    keptInBackup?: number;
    held?: number;
    heldAndLost?: number;
    medianSecondsToComplete?: number;
    seconds?: number;
    invalidReason?: string | null;
  } | null;
}

export interface RunEvent {
  id: number;
  attempt: number;
  seq: number;
  type: string;
  store: string | null;
  message: string;
  data: { when: string; complete: number; deleted: number; found: Record<string, number> } | null;
  at: string;
}

export interface Finding {
  rule: number;
  title: string;
  store: string;
  usersAffected: number;
  cause: string;
  fix: string;
  examples: { subject: string; record: string; when: string }[];
}

export interface Scenario {
  number: number;
  title: string;
  rule: string;
}

export interface MappedField {
  store: string;
  type: string;
  field: string;
  category: string;
  source: "rules" | "model";
  status: "suggested" | "confirmed" | "rejected";
}

export interface Member {
  accountId: string;
  email: string;
  role: Role;
}

export class ApiError extends Error {
  status: number;

  constructor(status: number, message: string) {
    super(message);
    this.status = status;
  }
}

async function call<T>(method: string, path: string, body?: unknown): Promise<T> {
  const token = document.cookie.match(/(?:^|; )XSRF-TOKEN=([^;]*)/)?.[1];
  const response = await fetch(path, {
    method,
    headers: {
      ...(body === undefined ? {} : { "Content-Type": "application/json" }),
      ...(token ? { "X-XSRF-TOKEN": decodeURIComponent(token) } : {}),
    },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await response.text();
  if (!response.ok) {
    let why = `The server answered ${response.status}`;
    try {
      why = JSON.parse(text).detail ?? why;
    } catch {
      // Not every refusal has a body.
    }
    throw new ApiError(response.status, why);
  }
  return (text ? JSON.parse(text) : undefined) as T;
}

export const get = <T>(path: string) => call<T>("GET", path);
export const post = <T = void>(path: string, body: unknown = {}) => call<T>("POST", path, body);
export const remove = (path: string) => call<void>("DELETE", path);
