package io.proofofdeletion.runner;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/** User 0 is deleted and user 1 is not. */
class JudgeTest {

    private static final Set<Integer> DELETED = Set.of(0);
    private static final Set<Integer> OTHERS = Set.of(1);
    private static final Snapshot BEFORE = snapshot("qdrant:0,1", "kafka:0,1");

    @Test
    void aCleanDeletionBreaksNothing() {
        var verdict = judge(seen("COMPLETE", "qdrant:1", "kafka:1"));

        assertThat(verdict.findings()).isEmpty();
        assertThat(verdict.cameBack()).isEmpty();
        assertThat(verdict.leftBehind()).isEmpty();
    }

    @Test
    void dataStillThereWhenReportedCompleteBreaksRuleOne() {
        var verdict = judge(seen("COMPLETE", "qdrant:0,1", "kafka:1"));

        assertThat(broken(verdict)).containsExactly("COMPLETE_MEANS_GONE/qdrant");
        assertThat(verdict.cameBack()).containsExactly(0);
    }

    @Test
    void dataThatReturnsBreaksRuleTwo() {
        var verdict = judge(seen("COMPLETE", "qdrant:1", "kafka:1"), seen("COMPLETE", "qdrant:0,1", "kafka:1"));

        assertThat(broken(verdict)).containsExactly("GONE_STAYS_GONE/qdrant");
        assertThat(verdict.cameBack()).containsExactly(0);
    }

    @Test
    void dataThatReturnsAndIsRemovedAgainStillCounts() {
        var verdict = judge(seen("COMPLETE", "qdrant:1", "kafka:1"), seen("COMPLETE", "qdrant:0,1", "kafka:1"),
                seen("COMPLETE", "qdrant:1", "kafka:1"));

        assertThat(broken(verdict)).containsExactly("GONE_STAYS_GONE/qdrant");
    }

    @Test
    void anUnfinishedDeletionThatIsStillThereHasNotYetBrokenRuleOne() {
        var verdict = judge(seen("IN_PROGRESS", "qdrant:0,1", "kafka:1"), seen("COMPLETE", "qdrant:1", "kafka:1"));

        assertThat(verdict.findings()).isEmpty();
    }

    @Test
    void anEventLeftInTheLogIsReportedButIsNotAUserComingBack() {
        var verdict = judge(seen("COMPLETE", "qdrant:1", "kafka:0,1"));

        assertThat(broken(verdict)).containsExactly("COMPLETE_MEANS_GONE/kafka");
        assertThat(verdict.cameBack()).isEmpty();
        assertThat(verdict.keptInLog()).containsExactly(0);
    }

    @Test
    void damageToAnotherUserBreaksRuleThree() {
        var verdict = judge(seen("COMPLETE", "kafka:1"));

        assertThat(broken(verdict)).containsExactly("NOBODY_ELSE_TOUCHED/qdrant");
    }

    @Test
    void dataLeftBehindByAnHonestFailureIsNotAUserComingBack() {
        var verdict = judge(seen("NEEDS_ATTENTION", "qdrant:0,1", "kafka:1"));

        assertThat(verdict.findings()).isEmpty();
        assertThat(verdict.cameBack()).isEmpty();
        assertThat(verdict.leftBehind()).containsExactly(0);
    }

    @Test
    void noFinalStateBreaksRuleFive() {
        var verdict = judge(seen("NONE", "qdrant:1", "kafka:1"));

        assertThat(broken(verdict)).containsExactly("IT_FINISHES/-");
        assertThat(verdict.unfinished()).containsExactly(0);
    }

    @Test
    void aProbeThatFindsNothingMakesTheBaselineFail() {
        var blind = snapshot("qdrant:", "kafka:0,1");

        assertThat(Judge.missingAtBaseline(blind, List.of("qdrant", "kafka"), Set.of(0, 1)))
                .containsExactly(Map.entry("qdrant", 2));
        assertThat(Judge.missingAtBaseline(BEFORE, List.of("qdrant", "kafka"), Set.of(0, 1))).isEmpty();
    }

    @Test
    void dataRemovedAfterAHoldWasAcceptedBreaksRuleFour() {
        var atHold = snapshot("qdrant:0,1", "kafka:0,1", "redis:0");

        var verdict = Judge.judge(DELETED, OTHERS, BEFORE, List.of(seen("HELD", "qdrant:1", "kafka:0,1")),
                Map.of(0, atHold));

        assertThat(broken(verdict)).containsExactly("HOLDS_RESPECTED/qdrant");
        assertThat(verdict.heldAndLost()).containsExactly(0);
    }

    @Test
    void dataKeptUnderAHoldIsNeitherLeftBehindNorLeftInTheLog() {
        var atHold = snapshot("qdrant:0,1", "kafka:0,1", "redis:0");

        var verdict = Judge.judge(DELETED, OTHERS, BEFORE, List.of(seen("HELD", "qdrant:0,1", "kafka:0,1")),
                Map.of(0, atHold));

        assertThat(verdict.findings()).isEmpty();
        assertThat(verdict.leftBehind()).isEmpty();
        assertThat(verdict.keptInLog()).isEmpty();
    }

    @Test
    void aCopyAddedForAnotherUserIsNotDamage() {
        var end = new Snapshot(Map.of("qdrant", Map.of(1, Set.of("record of 1", "a second copy")),
                "kafka", Map.of(1, Set.of("record of 1"))));

        var verdict = judge(new Observation("test", Map.of(0, "COMPLETE"), end));

        assertThat(verdict.findings()).isEmpty();
    }

    private static Judge.Verdict judge(Observation... observations) {
        return Judge.judge(DELETED, OTHERS, BEFORE, List.of(observations));
    }

    private static List<String> broken(Judge.Verdict verdict) {
        return verdict.findings().stream().map(finding -> finding.rule() + "/" + finding.store()).toList();
    }

    private static Observation seen(String stateOfUserZero, String... stores) {
        return new Observation("test", Map.of(0, stateOfUserZero), snapshot(stores));
    }

    /** {@code "qdrant:0,1"} means Qdrant holds a record of each of users 0 and 1. */
    private static Snapshot snapshot(String... stores) {
        var all = new LinkedHashMap<String, Map<Integer, Set<String>>>();
        for (String store : stores) {
            String[] parts = store.split(":", -1);
            var users = new LinkedHashMap<Integer, Set<String>>();
            if (!parts[1].isEmpty()) {
                for (String user : parts[1].split(",")) {
                    users.put(Integer.valueOf(user), Set.of("record of " + user));
                }
            }
            all.put(parts[0], users);
        }
        return new Snapshot(all);
    }
}
