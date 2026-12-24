# Release 0.1: how it works, and where it differs from the plan

## Parts

| Part | Where | What it is |
|---|---|---|
| Sample app | `sample-app/` | Support tickets with AI search (Java 21, Spring Boot). Holds the reference deletion engine. |
| Indexer | `indexer/` | Python service: consumes ticket events, writes embeddings to Qdrant, answers embed and compose calls. |
| Runner | `runner/` | Command-line harness: seeds users, breaks things, reads every store, judges. Shares no code with the app. |
| Stack | `deploy/` | PostgreSQL, Kafka, Redis, Qdrant and Toxiproxy, all on 127.0.0.1 in the 46xxx port range. |

The app reaches every store through Toxiproxy. The runner reads each store directly, so a fault never blinds it.

## One run

1. Check the test-environment marker table. Without it the runner changes nothing.
2. Empty every store and start the app and indexer in the chosen mode.
3. Create the users, each with one ticket, and search once per user to fill the cache.
4. **Baseline:** PostgreSQL, Redis, Qdrant and Kafka must each show every user. If not, the run is invalid.
5. Take a `pg_dump` of the app database.
6. Run the scenario. It must confirm the fault was **felt**; a fault that did nothing makes the run invalid.
7. Wait three seconds, look once more, and judge.

Every run writes `results/<time>/<mode>-s<scenario>-seed<n>/run.json`, with its findings and event history.

## What the numbers mean

| Term | Meaning |
|---|---|
| Came back | A user the app reported `COMPLETE` was then found in PostgreSQL, Redis or Qdrant. This is the headline number. |
| Left behind | The app never reported `COMPLETE`, and the data is still in one of those stores. An honest failure. |
| Readable in Kafka | An erased user's event can still be read from the topic, with whatever keys still exist. |

Kafka is counted apart on purpose. A normal delete leaves its events in the log until retention ends, so counting
them as "came back" would make it fail every run whatever the scenario did, and the comparison would look rigged.
It still breaks rule 1, and the report says so.

## The three modes

| Mode | Steps |
|---|---|
| normal | database, cache, vectors, once each, inside the request |
| retrying | the same three, saved and retried |
| guarded | hold-check, ledger, cancel-queued, vectors, cache, database, destroy-key, sweep, verify |

All three have the same time limits on outside calls.

## Scenarios

| # | How the failure is produced | Proof it was felt |
|---|---|---|
| 1 | The indexer is paused, a second ticket is created per user, the users are deleted, the indexer resumes | The events were still waiting when deletion was asked for |
| 2 | After deletion the indexer is stopped and its consumer group reset to the start | The group had old events to read again |
| 3 | Replies from the model service are delayed 8s, so a search reads before the deletion and caches after it | Every search finished after its user's deletion began |
| 4 | A test hook halts the app just after each workflow step, before the step is recorded | The container exited, once per step |
| 5 | Toxiproxy drops Qdrant's replies; requests still arrive | Points were gone although the app had not heard back |
| 6 | The Qdrant proxy is disabled | The points were still there |

The seed fixes the markers, which users are deleted and the order. Thread timing still varies.

## What each guard does

Guarded mode with only one guard on, scenarios 1 to 3, 100 users a run, 20 deleted, one seed:

| Only this guard on | 1. Delayed event | 2. Replay | 3. Slow reader | Kafka readable |
|---|---|---|---|---|
| `write-then-check` | held | held | held | yes |
| `ledger-filter` | held | held | came back | yes |
| `key-destroy` | held | held | came back | no |
| `second-sweep` | held | came back | came back | yes |

Switching off one guard at a time, with the other three on, is noticed for `write-then-check` (scenario 3) and
`key-destroy` (Kafka, scenarios 1 to 3). It is not noticed for `ledger-filter` or `second-sweep`, because another
guard covers the same case. No scenario yet fails for the lack of either one alone.

## Choices made where the plan left room

- **The answer cache is one Redis hash per user**, so a normal delete can remove "the cache key".
- **The slow part of a search is composing the answer**, a call to the model service. That gives scenario 3 a place
  to be slow without touching the connections the deletion uses, and it is where a real app with a language model
  is slow.
- **A consumer that finds a user erased deletes their points, and does not merely skip the event.** An earlier
  attempt may have written and crashed before its check, and the key may be gone by the retry.
- **The failpoint lives in the sample app** and is off unless `TEST_HOOKS=true`. An app without it would need a
  timed kill, which is not built.
- **Guards can be switched off** with `--disable-guard`, to show the runner notices.
- **Embeddings are a hashed bag of words**, not a model. Whether a point exists does not depend on search quality.
  The AI leak test in 0.3 needs a real model.

## Not in this release

| Item | Status |
|---|---|
| Restoring the backup (scenario 8) and the restore gate | 0.3. The backup is taken and counted as kept, not restored. |
| Rule 4, holds | The engine checks for a hold, but no scenario places one (scenario 10, 0.3). Reported as "not tested". |
| Fault expiry watchdog | 0.2. A runner that exits or gets Ctrl-C cleans up; one killed outright leaves faults on until the next run. |
| `artifact` table | Not needed while every store can be cleared by user ID. Needed once chunks or shared cache entries exist. |
| Dead-letter topic | The indexer retries the same event until it succeeds. Scenario 7 (0.3) adds the dead-letter path. |
| Job signing, server, web app | 0.2. |
| Time until a returned copy was removed, cost to normal requests | Needed for the 1.0 benchmark. |

## Known limits of the guarded mode

- A request that timed out can still reach a store after the sweep. A repeat sweep runs every 60s for 10 minutes,
  which shortens the window but does not close it. No scenario measures it yet.
- A search that caches and then crashes before its ledger check leaves an entry until the repeat sweep or the
  one-hour expiry. No scenario covers this.
- The ledger and keys are in a separate database on the same PostgreSQL server here. A real deployment should put
  them on a separate server with its own backups; losing them loses the record of who was erased.
