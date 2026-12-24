package io.proofofdeletion.runner;

/** The run proves nothing either way. */
public class InvalidRun extends RuntimeException {

    public InvalidRun(String reason) {
        super(reason);
    }
}
