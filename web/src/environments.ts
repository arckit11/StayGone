import type { AppRecord, Environment } from "./api";

export interface Place {
  app: string;
  appId: string;
  environment: Environment;
}

export const places = (apps: AppRecord[]): Place[] =>
  apps.flatMap((app) => app.environments.map((environment) => ({ app: app.name, appId: app.id, environment })));

/** The environment in the address, or the one last looked at, or else the first that can be tested. */
export function choosePlace(all: Place[], wanted?: string): Place | undefined {
  const remembered = localStorage.getItem("environment");
  const found =
    all.find((p) => p.environment.id === wanted) ??
    all.find((p) => p.environment.id === remembered) ??
    all.find((p) => p.environment.kind === "test") ??
    all[0];
  if (found) {
    localStorage.setItem("environment", found.environment.id);
  }
  return found;
}

/** What can be run is what the runners offer: those online, or else those seen before. */
export function offered(environment: Environment) {
  const seen = environment.runners.filter((r) => r.lastSeen);
  const online = seen.filter((r) => r.online);
  return new Set((online.length ? online : seen).flatMap((r) => r.scenarios));
}

export const isConnected = (environment: Environment) => [...offered(environment)].some((n) => n > 100);
