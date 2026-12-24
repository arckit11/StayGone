package io.proofofdeletion.sample.testing;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import io.proofofdeletion.sample.deletion.DeletionSteps;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/test")
@ConditionalOnProperty(name = "pod.test-hooks", havingValue = "true")
class TestHooksController {

    record CrashAfter(String step, UUID userId) {
    }

    private final DeletionSteps steps;
    private final Failpoints failpoints;

    TestHooksController(DeletionSteps steps, Failpoints failpoints) {
        this.steps = steps;
        this.failpoints = failpoints;
    }

    @GetMapping("/steps")
    List<String> steps() {
        return steps.names();
    }

    record Pause(Set<UUID> userIds) {
    }

    /** Stops these users' deletions once their first data has gone, until released. */
    @PostMapping("/pause-halfway")
    void pauseHalfway(@RequestBody Pause request) {
        failpoints.pauseHalfway(request.userIds());
    }

    @GetMapping("/paused")
    Set<UUID> paused() {
        return failpoints.paused();
    }

    @PostMapping("/release")
    void release() {
        failpoints.release();
    }

    @PostMapping("/crash-after")
    void crashAfter(@RequestBody CrashAfter request) {
        failpoints.arm(request.step(), request.userId());
    }
}
