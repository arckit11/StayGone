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
  scenarios: number[];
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
  number: number;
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

export interface Watch {
  users: number;
  returned: number;
  everReturned: number;
  lastChecked: string | null;
  since: string | null;
  every: number | null;
  keep: string | null;
  results: { environment: string; subject: string; store: string; state: string; added: string | null;
    checkedAt: string; returnedAt: string | null }[];
}

export interface RunDetail {
  run: Run;
  findings: Finding[];
  app: string;
  environment: string;
}

export interface AppStatus {
  appId: string;
  app: string;
  runId: string | null;
  runNumber: number | null;
  state: RunState | null;
  scenario: number | null;
  finishedAt: string | null;
  cameBack: number;
  stores: string[];
  ciUsed: boolean;
}

export interface Failure {
  runId: string;
  app: string;
  scenario: number;
  mode: string;
  rule: number;
  stores: string[];
  brokenRuns: number;
  runs: number;
  lastSeen: string;
}

export interface Summary {
  apps: AppStatus[];
  failures: Failure[];
}

export interface Schedule {
  environmentId: string;
  scenarios: number[];
  mode: string;
  users: number;
  deletes: number;
  nextAt: string;
}

export interface ModeCount {
  mode: string;
  runs: number;
  broughtBack: number;
  broken: number;
}

export interface Activity {
  at: string;
  who: string | null;
  action: string;
  detail: string | null;
}

export interface AlertChannel {
  id: string;
  url: string;
  createdAt: string;
  waiting: number;
  lastError: string | null;
}

export interface CiToken {
  id: string;
  name: string;
  createdAt: string;
  lastUsed: string | null;
}

export interface ReportSummary {
  id: string;
  runId: string;
  scenario: number;
  mode: string;
  state: RunState;
  createdAt: string;
  app: string;
  runNumber: number;
}

export interface SignedReport {
  report: string;
  signature: string;
  publicKey: string;
}

export interface Report {
  app: string;
  environment: string;
  outcome: RunState;
  generatedAt: string;
  runId: string;
  runNumber?: number;
  checked: { scenario: string; mode: string; seed: number; fakeUsers: number; erased: number;
    stores: string[] | null; window: string; guardsSwitchedOff: string };
  results: Record<string, number | string | null>;
  findings: { rule: number; title: string; store: string; usersAffected: number; likelyCause: string }[];
  kept: string[];
  notCovered: string[];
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
export const put = (path: string, body: unknown) => call<void>("PUT", path, body);
export const remove = (path: string) => call<void>("DELETE", path);
