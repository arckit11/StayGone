package io.proofofdeletion.runner;

/** The likely cause of a broken rule and what usually fixes it, from the failure that was being produced. */
public final class Causes {

    public record Explanation(String cause, String fix) {
    }

    private Causes() {
    }

    public static Explanation explain(int scenario, Judge.Rule rule, String store) {
        return switch (rule) {
            case COMPLETE_MEANS_GONE -> Judge.RETAINING.contains(store)
                    ? new Explanation("The events are still readable in the topic; a log cannot delete one record.",
                    "Encrypt personal fields in events with a key per user, and destroy the key on deletion.")
                    : new Explanation("The deletion was reported complete while the record was still there.",
                    "Report complete only after reading every store back.");
            case GONE_STAYS_GONE -> returned(scenario);
            case NOBODY_ELSE_TOUCHED -> new Explanation("Data of users who were not deleted changed.",
                    "Scope every delete to the deleted user's own ID.");
            case HOLDS_RESPECTED -> new Explanation("Data under a legal hold was removed.",
                    "Check for holds before deleting anything.");
            case IT_FINISHES -> new Explanation(
                    "The request reached no final state: nothing saved its progress when the engine stopped.",
                    "Save each step of the deletion and resume it after a restart.");
        };
    }

    private static Explanation returned(int scenario) {
        return switch (scenario) {
            case 1 -> new Explanation("The indexer processed an event queued before the deletion and wrote the data "
                    + "again.", "Write, then check the deletion ledger and remove your own write; commit the offset "
                    + "only after that check.");
            case 2 -> new Explanation("Replayed events were processed again and rebuilt the data.",
                    "Filter consumers against a deletion ledger and destroy the user's event key.");
            case 3 -> new Explanation("A search that read the data before the deletion cached its answer afterwards.",
                    "After writing to the cache, check the ledger and remove the entry if the user is erased.");
            default -> new Explanation("A write arrived after the deletion.",
                    "Keep a ledger of erased IDs, and refuse or undo late writes.");
        };
    }
}
