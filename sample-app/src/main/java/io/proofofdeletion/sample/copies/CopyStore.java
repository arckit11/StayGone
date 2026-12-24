package io.proofofdeletion.sample.copies;

import java.util.UUID;

/** A place a user's text has been copied to, which a deletion has to reach. */
public interface CopyStore {

    String name();

    /** Removes every copy belonging to the user. Running it twice does no harm. */
    void delete(UUID userId);

    long count(UUID userId);
}
