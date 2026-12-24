# StayGone: proof of deletion

Does deleted user data come back? This project deletes users from an app while things go wrong (late events, replays,
slow readers, crashes, lost replies, outages), then reads every store itself to see what is there.

Release 0.1 is the core: a sample app that copies user data into several stores, a deletion engine with three modes,
failure scenarios and a command-line report. Release 0.2 adds the platform around it: a server with logins,
workspaces and roles, a web app, and a runner that collects jobs from the server. Release 0.3 widens what is covered:
ten scenarios; PostgreSQL, Kafka, Redis and Qdrant plus pgvector, MongoDB, Elasticsearch, S3 storage and Chroma; a
mapping assistant that suggests which fields hold personal data; and a test of what an AI search still says about
erased users. Release 0.4 adds protection: guard libraries for Java and Python, testing of an app of your own,
watch mode for production, alerts, a CI plugin and signed reports. Release 1.0 adds the StayGone web app, daily runs,
a resumable 600-run benchmark, a load test, a security review and a Helm chart.

**[Install and finish a first run](docs/install.md)** · **[Test your own app](docs/connect.md):** describe it in one
file; no code changes.

## Run it

You need Linux, Java 21, Maven, Node 24 and Docker with Compose. Allow about 4 GB of free memory, or 3 GB with
`--stores core`.

```bash
./pod build                                   # compile, test, build the web app and the images
./pod server                                  # start the server and web app
```

Run `./pod build` again after changing any source, with the agent stopped.

### In the browser

1. Open http://127.0.0.1:47080 and create an account.
2. **App setup:** add an app, then a **test** environment, then a runner in that environment.
3. Copy the `./pod agent --server … --register …` command it shows, and run it in a terminal. Leave it running;
   next time `./pod agent` is enough.
4. **Scenarios:** choose how to break the deletion, which design to test and how many seeds. The same screen can run
   your choice every day.

| Screen | What it shows |
|---|---|
| Overview | Which apps had deleted users come back, the latest run store by store, open failures and the watch |
| App setup | The runner, the stores it could see test users in, and fields that may hold personal data |
| Live run | Each store over time, playing back, with what happened in order |
| Failures | How the data returned, a suggested fix, whether each design holds, and the records found |
| Watch | Erased users being rechecked in your stores |
| Reports | Signed reports. Anyone can check one without an account at `/#/verify` |
| Settings | People, CI tokens, which alerts your webhooks get, and who did what |

Owners manage members, engineers run tests, auditors only read. A member must have signed up before being added.
A time on a timeline is when the runner first **saw** a change in a store, not the instant it was made.

### In the terminal, without the server

```bash
./pod run --users 100 --delete 20             # all ten scenarios in all three modes, small
./pod run                                     # the same with 500 users a run, deleting 50
```

Other options:

```bash
./pod run --mode guarded --scenario 3         # one scenario, one mode
./pod run --seeds 20                          # repeat with 20 seeds
./pod run --disable-guard write-then-check    # switch a guard off; the runner should notice
./pod run --break-probe qdrant                # blind a probe; the run must come out INVALID
./pod run --mode guarded --fail-on-violation  # exit 1 if any rule is broken
./pod run --stores core                       # only PostgreSQL, Kafka, Redis and Qdrant
./pod run --stores mongodb,s3                 # those and the stores named
```

Exit status is 0 when every run was valid, 2 when any run was invalid, and 1 with `--fail-on-violation` when a rule
was broken. Reports are written to `results/`.

### Your own app

```bash
./pod test --app pod.yaml                                  # create fake users, delete some, read every store
./pod watch add --app pod.yaml id=4711                     # remember a user you have erased
./pod watch run --app pod.yaml --every 3600 --send         # look for them; reads only
```

[docs/connect.md](docs/connect.md) has the file format and a worked example with listmonk.

### Keep erased users from returning

[guard-java](guard-java) and [guard-python](guard-python) hold the reusable parts of the guarded design: a ledger of
erased IDs, a checked write, a filter for event consumers and a restore gate. The sample app and its indexer use them.

```java
var ledger = new DeletionLedger(guardDataSource);          // a database of its own, not restored with the app's
ledger.record(userId);                                     // first, before removing anything
new CheckedWrite(ledger).write(userId,
        () -> cache.put(userId, answer), () -> cache.delete(userId));
```

### Find personal data

After a run, so that the stores hold something:

```bash
./pod map                                     # suggest fields, by rules
./pod map --model                             # also let the local model judge what the rules leave unclear
./pod map --send                              # and send the field names to the server, to be confirmed there
```

`--send` needs a registered runner. The rules miss most personal data that is not named for what it is, so read
[the measured precision and recall](docs/mapping-results.md) before trusting a list.

### Ask the AI search about erased users

```bash
./pod leak                                    # 500 users, 50 erased, three modes, with and without a late event
```

### Stop it

```bash
./pod down                                    # stop everything; accounts and results are kept
./pod down --data                             # stop everything and delete the server's data too
```

Stop a running `./pod agent` with Ctrl-C first.

The runner **erases all data** in the stack before each run. It refuses to start unless the app database holds the
test-environment marker table that `deploy/postgres-init` creates.

## Check it

```bash
./scripts/check_0_2.py                        # kill -9 the runner mid-fault; read across workspaces
cd web && npm run e2e                         # the web app in Chrome, with a real runner
```

Both need `./pod server` running, take a few minutes, and use the test stack, so stop your own agent first. They
leave a few `@example.test` accounts on the server.

`check_0_2.py` is the release 0.2 "done when" test: killing the runner mid-run leaves no fault active, and one
workspace cannot read another's data.

This setup is for one machine. The server has no HTTPS, anyone who can reach it can sign up, and the default
database passwords are public. Change all three before putting it on a network: see
[the security review](docs/security.md). For a cluster there is a [Helm chart](deploy/helm/proof-of-deletion).

[`loadtest/run.sh`](loadtest/run.sh) sends the server 50 runs of 100 events a second each, with k6 in a container:
[the result](docs/load-test.md).

## The three deletion modes

- **normal:** delete the database rows, the cache key and every copy once.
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
7. A dead-letter event is retried a day later.
8. A backup from before the deletion is restored.
9. Embeddings are being copied to a new model's collection during deletion.
10. A legal hold arrives halfway through a deletion.

## First results

All ten scenarios in all three modes, against all nine stores: one seed, 500 users a run, 50 deleted, on 24 December
2026. All 30 runs were valid.

| Scenario | normal | retrying | guarded |
|---|---|---|---|
| 1. Delayed event | 50 came back | 50 came back | held |
| 2. Replay | 50 came back | 50 came back | held |
| 3. Slow reader | 50 came back | 50 came back | held |
| 4. Engine killed | some left behind, never complete | held in live stores | held |
| 5. Reply lost | reported failure, later copies left behind | held in live stores | held |
| 6. Store unreachable | reported failure, data left behind | held in live stores | held |
| 7. Dead letter retried | 50 came back | 50 came back | held |
| 8. Backup restored | 50 came back | 50 came back | held |
| 9. Model migration | 50 came back | 50 came back | held |
| 10. Hold halfway | 25 held users lost data | 25 held users lost data | held |

Both unguarded modes also leave erased users' events readable in Kafka, which breaks rule 1 wherever they report
complete.

**This is a smoke result, not the benchmark.** It is one seed per cell, so do not quote a percentage from it. The
release 1.0 benchmark uses 20 seeds and [has not been run yet](docs/benchmark.md): `./pod bench` runs it.

Also measured: [what the AI search still says about erased users](docs/leak-results.md), and
[how well the mapping assistant finds personal data](docs/mapping-results.md).

## What a report proves

That in one run, with the fault named, the stores listed did or did not hold an erased user's data, up to three
seconds after the run ended. It does not cover other stores, other faults or later times, or backups except as the
restore scenario uses one, and it is not a legal certificate. A signature shows that the server signed the report and
that it has not been altered, not that the runner or the app behaved honestly.

How the harness works, what each number means and what is left for later releases: [docs/design.md](docs/design.md).
