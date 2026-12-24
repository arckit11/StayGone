package io.proofofdeletion.sample.deletion;

import java.util.UUID;
import java.util.function.Function;

/** One idempotent step of a deletion: running it twice does no harm. */
record Step(String name, Function<UUID, Outcome> action) {

    enum Outcome {
        DONE,
        /** Not an error: the step is waiting for something, and will be tried again. */
        NOT_YET,
        /** The data must be kept, so the deletion stops here. */
        HELD
    }
}
