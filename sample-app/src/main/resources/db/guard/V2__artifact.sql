-- Where a user's data went when it cannot be found again by user ID: here, answers shared between searchers.
CREATE TABLE artifact (
    subject_id   uuid NOT NULL,
    store        text NOT NULL,
    object_id    text NOT NULL,
    derived_from text NOT NULL,
    PRIMARY KEY (subject_id, store, object_id)
);
