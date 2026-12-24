/** What each scenario is called on screen. The server holds the rules; these are only its words for people. */
export interface Words {
  name: string;
  detail: string;
  /** What happened at the moment of the fault, as a timeline marks it. */
  moment: string;
  /** The start of the sentence "… put deleted users back". */
  cause: string;
}

export const SCENARIOS: Record<number, Words> = {
  1: { name: "Late event", detail: "An old “ticket created” event arrives after deletion",
    moment: "Old event delivered", cause: "A late event" },
  2: { name: "Kafka replay", detail: "A consumer is reset and reads old events again",
    moment: "Events replayed", cause: "A replayed event" },
  3: { name: "Slow cache refill", detail: "A slow read writes the cache after it was cleared",
    moment: "Slow read released", cause: "A slow read" },
  4: { name: "Killed mid-deletion", detail: "The deletion service stops after each step",
    moment: "Service killed", cause: "A crash in the middle of deleting" },
  5: { name: "Lost reply", detail: "Qdrant deletes, but its answer never arrives",
    moment: "Replies lost", cause: "A lost reply" },
  6: { name: "Store unreachable", detail: "Qdrant is offline during the deletion",
    moment: "Store unreachable", cause: "An unreachable store" },
  7: { name: "Dead-letter retry", detail: "A failed event is retried a day later",
    moment: "Dead letters retried", cause: "A retried dead-letter event" },
  8: { name: "Backup restore", detail: "A copy from before the deletion is restored",
    moment: "Backup restored", cause: "A restored backup" },
  9: { name: "Embedding model change", detail: "Vectors are copied to a new collection mid-deletion",
    moment: "Vectors copied", cause: "A change of embedding model" },
  10: { name: "Legal hold", detail: "A hold arrives halfway through", moment: "Hold placed",
    cause: "A legal hold placed halfway" },
  101: { name: "Plain deletion", detail: "Users are deleted, with nothing going wrong",
    moment: "Users deleted", cause: "The app’s own deletion" },
  102: { name: "Changes during deletion", detail: "Users are changed while they are being deleted",
    moment: "Writes raced the deletion", cause: "A write racing the deletion" },
  103: { name: "Backup restore", detail: "A backup from before the deletion is restored",
    moment: "Backup restored", cause: "A restored backup" },
};

export const scenarioName = (number: number) => SCENARIOS[number]?.name ?? `Scenario ${number}`;

export const MODES: Record<string, [string, string]> = {
  normal: ["Normal", "delete once from each store"],
  retrying: ["Retrying", "saved steps with retries"],
  guarded: ["Guarded", "with the guard library"],
  connected: ["Connected", "your app’s own deletion"],
};

export const modeName = (mode: string) => MODES[mode]?.[0] ?? mode;

/** The guard library's real calls, for the scenarios it has one for. */
export function fixCode(scenario: number): string | undefined {
  if ([1, 2, 7, 9].includes(scenario)) {
    return `var filter = new ConsumerFilter(ledger);

// In the consumer, in place of the bare write:
filter.handle(event.userId(),
    () -> vectors.upsert(event),        // apply
    () -> vectors.delete(event.id()));  // remove, if erased`;
  }
  if (scenario === 3 || scenario === 102) {
    return `var checked = new CheckedWrite(ledger);

// Writes, asks the ledger again, and undoes if erased:
checked.write(userId,
    () -> cache.put(key, answer),
    () -> cache.delete(key));`;
  }
  if (scenario === 8 || scenario === 103) {
    return `// After restoring, before the app serves anyone:
new RestoreGate(ledger).apply(
    erasedIds -> eraseAll(erasedIds));`;
  }
  return undefined;
}
