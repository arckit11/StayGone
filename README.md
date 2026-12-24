# Proof of deletion

Does deleted user data come back? This project deletes users from an app while things go wrong (late events, replays,
slow readers, crashes, lost replies, outages), then reads every store itself to see what is there.

Release 0.1 is the core: a sample app that copies user data into PostgreSQL, Kafka, Redis and Qdrant, a deletion
engine with three modes, six failure scenarios and a command-line report.

## Run it

You need Linux, Java 21, Maven and Docker with Compose. Allow about 3 GB of free memory.

```bash
./pod build                                   # compile, run the unit tests, build the images
./pod run --users 100 --delete 20             # all six scenarios in all three modes, small
./pod run                                     # the same with 500 users a run, deleting 50
./pod down                                    # remove the stack and its data
```

Run `./pod build` again after changing any source.

Other options:

```bash
./pod run --mode guarded --scenario 3         # one scenario, one mode
./pod run --seeds 20                          # repeat with 20 seeds
./pod run --disable-guard write-then-check    # switch a guard off; the runner should notice
./pod run --break-probe qdrant                # blind a probe; the run must come out INVALID
./pod run --mode guarded --fail-on-violation  # exit 1 if any rule is broken
```

Exit status is 0 when every run was valid, 2 when any run was invalid, and 1 with `--fail-on-violation` when a rule
was broken. Reports are written to `results/`.

The runner **erases all data** in the stack before each run. It refuses to start unless the app database holds the
test-environment marker table that `deploy/postgres-init` creates.

## The three deletion modes

- **normal:** delete the database rows, the cache key and the embeddings once.
- **retrying:** the same steps, saved and retried until they succeed.
- **guarded:** a ledger of erased IDs, write-then-check in every writer, a key per user for Kafka events, a second
  sweep and a read-back before reporting complete.

## The scenarios

1. A delayed "ticket created" event arrives after deletion.
2. A Kafka consumer is reset and replays old events.
3. A slow reader refills the cache after it was cleared.
4. The engine is killed after each workflow step.
5. Qdrant applies a delete but the reply is lost.
6. Qdrant is unreachable during deletion.

## First results

One seed, 500 users a run, 50 deleted, on 24 December 2026. All 18 runs were valid.

| Scenario | normal | retrying | guarded |
|---|---|---|---|
| 1. Delayed event | 50 came back | 50 came back | held |
| 2. Replay | 50 came back | 50 came back | held |
| 3. Slow reader | 50 came back | 50 came back | held |
| 4. Engine killed | some left behind, never complete | held in live stores | held |
| 5. Reply lost | reported failure, data gone | held in live stores | held |
| 6. Store unreachable | reported failure, data left behind | held in live stores | held |

Both unguarded modes also leave erased users' events readable in Kafka, which breaks rule 1 wherever they report
complete.

**This is a smoke result, not the benchmark.** It is one seed per cell, so do not quote a percentage from it. The
release 1.0 benchmark uses 20 seeds.

## What a report proves

That in these runs, with these faults, the four stores did or did not hold an erased user's data, up to three seconds
after the run ended. It does not cover other stores, other faults, later times or backups, and it is not a legal
certificate.

How the harness works, what each number means and what is left for later releases: [docs/design.md](docs/design.md).
