package io.proofofdeletion.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BenchTest {

    @Test
    void aRateFromFewRunsIsShownAsUncertain() {
        // Twenty of twenty still leaves room for one run in six to behave otherwise.
        assertThat(Bench.wilson(20, 20)[0]).isBetween(0.83, 0.84);
        assertThat(Bench.wilson(20, 20)[1]).isEqualTo(1);
        assertThat(Bench.wilson(0, 20)[0]).isZero();
        assertThat(Bench.wilson(0, 20)[1]).isBetween(0.16, 0.17);
        assertThat(Bench.wilson(10, 20)[0]).isBetween(0.29, 0.30);
    }

    @Test
    void aStoppedBenchmarkGoesOnWhereItWasAndRepeatsOnlyInvalidRuns(@TempDir Path out) throws IOException {
        var plan = new Bench.Plan(List.of(1, 2), List.of("normal", "guarded"), 1, 2, 500, 50);
        var made = new ArrayList<String>();
        Bench.Run first = (scenario, mode, seed, directory) -> {
            made.add(mode + " " + scenario + " " + seed);
            return result(mode, scenario, seed, !(scenario == 2 && seed == 1 && mode.equals("normal")));
        };
        assertThat(Bench.execute(out, plan, Duration.ofDays(1), first)).isTrue();
        assertThat(made).hasSize(8).startsWith("normal 1 1", "guarded 1 1", "normal 2 1");

        made.clear();
        assertThat(Bench.execute(out, plan, Duration.ofDays(1), first)).isTrue();
        assertThat(made).containsExactly("normal 2 1");
        String report = Files.readString(out.resolve("benchmark.md"));
        // Two valid attempts are not made of one invalid run: it stays counted as invalid, twice.
        assertThat(report).contains("| 2 | normal | 1 | 2 |").contains("How long a returned copy stayed readable");
        assertThat(report).contains("Unfinished: 7 of 8");

        assertThat(Bench.execute(out.resolve("later"), plan, Duration.ZERO, first)).isFalse();
        assertThat(Files.readString(out.resolve("later/benchmark.md"))).contains("Unfinished: 0 of 8");
        assertThatThrownBy(() -> Bench.execute(out, new Bench.Plan(List.of(1), List.of("normal"), 1, 1, 100, 10),
                Duration.ofDays(1), first)).hasMessageContaining("another --out");
    }

    private static RunResult result(String mode, int scenario, long seed, boolean valid) {
        return new RunResult(mode, scenario, "s", seed, 500, 50, "", valid, valid ? null : "no", List.of(), 0, 0, 0,
                0, 0, 0, 0, List.of("postgres"), 1.5, 30, Map.of(), List.of(), 40);
    }
}
