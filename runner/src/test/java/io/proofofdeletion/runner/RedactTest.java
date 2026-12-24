package io.proofofdeletion.runner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RedactTest {

    @Test
    void removesAddressesAndContentMarkersAndHashesIds() {
        String id = "3f2b8c1a-9d4e-4f7a-8b6c-1a2b3c4d5e6f";

        String cleaned = Redact.clean("user " + id + " from ann@example.test wrote podm0123456789abcdef0123");

        assertEquals("user " + Redact.hash(id) + " from ‹email› wrote ‹value›", cleaned);
    }

    @Test
    void cutsLongTextSoThatAStackTraceCannotCarryARecordOut() {
        assertTrue(Redact.clean("x".repeat(10_000)).length() <= 501);
    }

    @Test
    void everyEventMessageIsCleaned() {
        var events = Events.unheard();

        events.emit(Events.ACTION, null, "duplicate key (email)=(ann@example.test)");

        assertTrue(events.history().getFirst().endsWith("duplicate key (email)=(‹email›)"));
    }
}
