import { SCENARIOS } from "./scenarios";
import { list, storeName } from "./ui";

export const RULES: Record<number, string> = {
  1: "Complete means gone",
  2: "Gone stays gone",
  3: "Nobody else is touched",
  4: "Holds are respected",
  5: "It finishes",
};

/** A broken rule as a sentence, such as "A replayed event puts deleted users back into Qdrant". */
export function failureTitle(scenario: number, rule: number, stores: string[]) {
  const cause = SCENARIOS[scenario]?.cause ?? `Scenario ${scenario}`;
  const where = list(stores.filter((s) => s !== "-").map(storeName));
  switch (rule) {
    case 1:
      return `${cause} leaves data in ${where} after “deleted”`;
    case 2:
      return `${cause} puts deleted users back into ${where}`;
    case 3:
      return `${cause} changes other users’ data in ${where}`;
    case 4:
      return `${cause} loses held data from ${where}`;
    default:
      return `${cause} leaves a deletion unfinished`;
  }
}
