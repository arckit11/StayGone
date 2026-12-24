package io.proofofdeletion.server.workspace;

/** In ascending order: each may do everything the one before it may. */
public enum Role {
    /** Reads results and reports. */
    AUDITOR,
    /** Also sets up apps and runners, and runs tests. */
    ENGINEER,
    /** Also manages access. */
    OWNER
}
