# How it works, and where it differs from the plan

## Parts

| Part | Where | What it is |
|---|---|---|
| Sample app | `sample-app/` | Support tickets with AI search (Java 21, Spring Boot). Holds the reference deletion engine. |
| Indexer | `indexer/` | Python service: consumes ticket events, embeds them with a small local model (BAAI/bge-small-en-v1.5), copies them into each store, answers embed and compose calls. |
| Runner | `runner/` | Command-line harness, or an agent that takes jobs from the server: seeds users, breaks things, reads every store, judges. Shares no code with the app. |
| Guard libraries | `guard-java/`, `guard-python/` | Ledger, checked write, consumer filter and restore gate, used by the sample app and indexer. |
| CI plugin | `ci/` | Queues runs with a CI token and fails the job unless all pass. |
| Mapping assistant | `assistant/` | Rules and a small local model that suggest which fields hold personal data. Runs in a container with no network. |
| Stack | `deploy/` | PostgreSQL with pgvector, Kafka, Redis, Qdrant and Toxiproxy, plus MongoDB, Elasticsearch, S3 storage (SeaweedFS) and Chroma when chosen. All on 127.0.0.1 in the 46xxx port range. |
| Server | `server/` | Java 21, Spring Boot and its own PostgreSQL: accounts, workspaces, run queue, results. Ports 47080 and 47432. |
| Web app | `web/` | React and TypeScript, served by the server. |

The app reaches every store through Toxiproxy. The runner reads each store directly, with its own probes, so a fault
never blinds it. `--stores` chooses which of pgvector, MongoDB, Elasticsearch, S3 and Chroma the app also copies into;
`core` leaves them out and only their containers are not started.

## One run

1. Check the test-environment marker table. Without it the runner changes nothing.
2. Empty every store and start the app and indexer in the chosen mode.
3. Create the users, each with one ticket, and search once per user to fill the cache.
4. **Baseline:** every store in use must show every user. If one does not, the run is invalid.
5. Take a `pg_dump` of the app database.
6. Run the scenario. It must confirm the fault was **felt**; a fault that did nothing makes the run invalid.
7. Wait three seconds, look once more, and judge.

A run during which the machine was suspended is invalid: cached answers expire while it sleeps, and would look like
data the deletions removed.

Every run writes `results/<time>/<mode>-s<scenario>-seed<n>/run.json`, with its findings and event history.

## What the numbers mean

| Term | Meaning |
|---|---|
| Came back | A user the app reported `COMPLETE` was then found in a store other than Kafka. This is the headline number. |
| Left behind | The app never reported `COMPLETE`, and the data is still in one of those stores. An honest failure. |
| Readable in Kafka | An erased user's event can still be read from the topic, with whatever keys still exist. |
| Held | A user put under a legal hold during the run. What the stores held when the hold was accepted must still be there at the end, except in Redis (a cache) and Kafka (a log). |

Kafka is counted apart on purpose. A normal delete leaves its events in the log until retention ends, so counting
them as "came back" would make it fail every run whatever the scenario did, and the comparison would look rigged.
It still breaks rule 1, and the report says so.

## The three modes

| Mode | Steps |
|---|---|
| normal | database, cache, then each copy (Qdrant and the chosen stores), once each, inside the request |
| retrying | the same, saved and retried |
| guarded | hold-check, ledger, cancel-queued, each copy, cache, database, destroy-key, sweep, verify |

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
| 7 | With Qdrant cut off, a second ticket per user fails three times and is set aside; Qdrant returns, the users are deleted, and the indexer is told a day has passed | Every user had a dead letter |
| 8 | After deletion the app and indexer are stopped, the backup is restored, and they start again | The restored database held every erased user while the app was still down |
| 9 | The copy of every embedding into a new collection is slowed at the new model, and the users are deleted while it holds what it read | The copy had read before the first deletion and had written nothing by the last |
| 10 | A test hook stops every deletion after its first removal; a hold is accepted for half the users; the deletions carry on | Every held user had data left to lose and an unfinished deletion |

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

Scenarios 7 to 10, guarded mode with guards switched off, 60 users a run, 20 deleted, one seed:

| Switched off | Scenario | Noticed? |
|---|---|---|
| `restore-gate` | 8 | Yes: 20 came back |
| `hold-recheck` | 10 | Yes: 10 held users lost data |
| `cancel-queued` | 7 | No: the retried event is sealed with a destroyed key |
| `cancel-queued` and `key-destroy` | 7 | Yes: dead letters and Kafka |
| `write-then-check` | 9 | No: the ledger filter covers it |
| `write-then-check` and `ledger-filter` | 9 | Yes: 20 came back in Qdrant |
| `write-then-check` and `ledger-filter` | 7 | No: the dead letters were cancelled |

So the plan's aim, that removing any one guard is caught, is met for `write-then-check`, `key-destroy`,
`restore-gate` and `hold-recheck`, and not for `ledger-filter`, `second-sweep` or `cancel-queued`: another guard
covers for each. `second-sweep` was not tried again against scenarios 7 to 10.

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
- **A legal hold means: stop erasing this person.** Whatever is still there when the hold is accepted stays; what
  was already removed is not brought back. The cache and the Kafka log are not covered.
- **Dead letters are rows in the app's database**, not a Kafka topic, and "a day later" is the indexer being told the
  time, through a test-only endpoint.
- **The restore gate runs on every start** of the app, before it serves anything, because it cannot tell from inside
  whether its database was restored. It skips users under a hold.
- **Every mode deletes from both Qdrant collections**, the live one and the one a migration fills. Scenario 9
  therefore shows the copy that writes after the deletion, not a forgotten collection. The app names them rather than
  asking for the list, so that a delete is a single request whose reply can be lost, which scenario 5 needs.
- **The support search and its shared answer cache** exist for the leak test. A shared answer can hold several
  users' text under a key that names none of them, so guarded mode records whose text went into each.

## The platform (release 0.2)

### Keeping workspaces apart

- Every workspace table has PostgreSQL Row-Level Security. The server connects as a role that is not a superuser,
  cannot bypass it and owns no table, and refuses to start otherwise.
- Each transaction names its workspace; with none named, the tables look empty.
- Foreign keys carry the workspace ID too, because key checks are not subject to the policies.
- The few lookups that must cross workspaces (finding a runner, finding expired leases) are database functions that
  return only what is needed.
- A non-member gets 404, not 403, so an ID does not reveal that something exists.

### Server and runner

- The runner only makes outbound calls, and keeps every password.
- A runner registers once with a token that lasts an hour, and then signs each request with its own Ed25519 key.
  The server signs each job. A job names a built-in scenario and bounded numbers, nothing that can be executed.
- A claimed run has a 15s lease, renewed by heartbeat. When it lapses the run is marked interrupted and queued
  again, up to three attempts, then abandoned. A runner that loses its lease, or cannot reach the server for a
  whole lease, abandons the run and removes its faults.
- Events carry the run, the attempt and a sequence number. The runner keeps each until the server confirms it, and
  the server ignores repeats.
- Before upload, IDs are hashed and email addresses and data values removed. A finding names where a record was
  found, never what it held. The "user 68" in a timeline is a fake user's position in the run.

### The watchdog

Before its first fault the runner writes a lease file and starts a small process in a session of its own. If the
file is not renewed for 6s, the watchdog removes every Toxiproxy fault, unpauses the indexer and starts the app and
indexer. In `check_0_2.py` the faults were gone 6 to 7s after a `kill -9`.

It is a process on the runner's machine, not a container beside the proxy. Whatever kills both, such as a reboot,
leaves faults on until the next run, which starts by removing them.

### Where 0.2 differs from the plan

| Plan | What is built |
|---|---|
| Watchdog beside the proxy | A detached process on the runner's machine, described above. |
| Settings: members, roles, CI tokens, alert channels | Members and roles. Tokens and alerts come with CI and watch mode in 0.4. |
| Scenario library screen | The scenarios are listed where a run is started. |
| App setup with a data map | Runner status and the stores it reaches. The data map is 0.3. |

Also worth knowing: sign-ins are held in memory, so restarting the server signs everyone out. Members are added by
the email of an existing account; there are no invitations. Actions are written to an audit log that has no screen
yet. Only one runner at a time can use a stack on one machine.

## Coverage (release 0.3)

### The data map

`./pod map` lists the fields in every store, takes up to five sample values of each, and gives them to the assistant
in a container with no network. The assistant's rules check names and formats; its model, off unless `--model` is
given, scores what the rules leave unclear from the names and masked samples. `--send` uploads the store, table and
field names with the kind and source, never a value, and IDs inside names are replaced. An engineer confirms or
rejects each in the web app. A later upload replaces the undecided suggestions and keeps the decisions.

The data map is a record for people. No scenario or probe reads it: the probes still know the sample app's stores, so
an app other than the sample is described by a file instead (see release 0.4).

How well the assistant does: [mapping-results.md](mapping-results.md).

### The AI leak test

`./pod leak` asks the support search 20 questions about each erased user that quote their markers: name, ticket
subject and body, email and phone. It asks before the deletion, to show the search can find the data at all, and
after it with and without the answer cache, in each mode, with and without a late ticket event. The app answers with
the passages it retrieved, so finding a marker needs no language model and no judgement.

Results: [leak-results.md](leak-results.md).

### Where 0.3 differs from the plan

| Plan | What is built |
|---|---|
| Assistant scores unclear fields with the model | Off by default: on the labelled schemas it raised two false alarms for each field it found. |
| About 10 schemas labelled by hand | Ten, labelled by the AI model that wrote the assistant. No person has checked them. |
| Data map drives the testing | It is stored and reviewed; the runner does not yet use it. |

## Protection (release 0.4)

### Guard libraries

`guard-java` and `guard-python` hold what an app can reuse: the ledger, the checked write (write, ask the ledger,
undo), the consumer filter and the restore gate. They need only PostgreSQL. The sample app and the indexer use them,
with the same switches as before, so the runner still notices each guard switched off. The per-user keys, the second
sweep, legal holds and the deletion workflow stay in the sample app.

### A connected app

A YAML file names the calls that create, delete, read and change a user, and the stores to read
([connect.md](connect.md)). The runner creates its own users with markers salted per run, waits until every store
shows them, and judges with the same rules. It empties nothing. It refuses unless the owner has put a marker in the
stores. Three scenarios, numbered from 101: plain deletion, changes during deletion, and a restored backup. Such a
runner tells the server which scenarios it offers, and is given only those.

The second app is [listmonk](https://github.com/knadh/listmonk) 6.2.0. 101 and 102 held. 103 broke *Gone stays
gone* for all erased users, as it must for any app with nothing to reapply deletions after a restore.

### Watch mode

The runner keeps the list of erased users in its own folder, mode 600, and drops entries after the period in the
file. Each look reads only. The server receives a keyed HMAC of each user's identifiers, the store and a state. The
key stays with the runner, so the server cannot test whether a given person is on the list. A store that cannot be
read reports *unknown*, which does not clear an earlier *returned*.

### Alerts, CI and reports

- A webhook is told when a watched user is first found again in a store, and when a run breaks a rule. Delivery is
  retried up to eight times with growing waits, so it may arrive twice. The server will not post to link-local
  addresses or, unless `POD_LOCAL_ALERTS=true`, to itself, and follows no redirects. Private networks are allowed,
  and the address is checked before the request resolves it again. That suits a server one team runs for itself. A
  public one, such as the hosted demo planned for 1.0, needs its outgoing traffic restricted as well.
- A CI token belongs to one test environment, can queue runs there and read them, and stops working if its maker
  loses the right to run tests. Only its hash is stored.
- A report is JSON, signed with the server's Ed25519 key behind a prefix that keeps it apart from job signatures. It
  lists the stores, scenario, time window, findings, what was kept and what was not covered. The verify page needs no
  account.

### Where 0.4 differs from the plan

| Plan | What is built |
|---|---|
| Screens for Watch, Reports and Settings | Watch is a section of the environment screen; Reports and Settings are screens. |
| Run tests on a schedule | Built in 1.0. |
| Two runs compared side by side | Not built. |
| A second app connects using only the documentation | listmonk connects, but the author of the guide wrote its file. Nobody else has tried the guide. |

## Release 1.0

The web app follows the StayGone mockup. Everything on it is counted or read from stored runs.

- **Timelines** are drawn from the runner's readings of the stores during a run. A change is placed where it was first
  seen. A store's row starts at the reading taken before anything was deleted, which every valid run passes.
- **Open failures** group a broken rule by environment, scenario and mode, and are open while the latest run of that
  combination still breaks it. "Does the fix hold?" counts runs of the same scenario in the same environment by mode.
- **Daily runs** are queued by the server at the chosen time. Nights missed while it was off are not made up.
- **Alerts** can be chosen by kind: a user returns, a run fails, a runner is silent for ten minutes, a run passes
  again.
- [The benchmark](benchmark.md), [the load test](load-test.md), [the security review](security.md),
  [installing](install.md) and a [Helm chart](../deploy/helm/proof-of-deletion).

### Where the web app differs from the mockup

| Mockup | What is built, and why |
|---|---|
| "Recheck now" on Watch | Not there. The runner only calls out, so the server cannot ask it to look. |
| Choosing the recheck interval and how long to watch in the browser | Shown, not chosen. They belong to the runner, which holds the list. |
| Alerts by email | Webhooks only. A Slack incoming webhook works. |
| People listed by name, with "Last active" | By email. Neither a name nor a last visit is recorded. |
| "Kept until 31 Dec" on Kafka and the backup | "Still in the log" and "Kept in the backup". The runner does not know the retention dates. |
| "Back at 33.2 s" | The time the runner first saw it, which may be later than when it was written. |
| `staygone/check@v1` | The action in this repository, at a commit you choose. Nothing is published. |

## Not in this release

| Item | Status |
|---|---|
| The 600-run benchmark | The command is built. The runs have not been made. |
| A hosted demo | Not set up. It needs a host, HTTPS and restricted outgoing traffic. |
| A stranger finishing a first run in 30 minutes | Not tried. |
| Time until a returned copy was removed | Not measured. The runner does not read the stores continuously. |
| The Helm chart on a cluster | Linted and rendered only. |
| Fault injection (lost replies, outages, crashes) against a connected app | Its stores are not behind a proxy the runner controls. |
| Two runs compared side by side | Not built. |

## Known limits of the guarded mode

- A request that timed out can still reach a store after the sweep. A repeat sweep runs every 60s for 10 minutes,
  which shortens the window but does not close it. No scenario measures it yet.
- A search that caches and then crashes before its ledger check leaves an entry until the repeat sweep or the
  one-hour expiry. No scenario covers this.
- A hold that arrives while a step is running does not stop that step. It stops the next one.
- The restore gate covers the app's database only. A restored snapshot of another store is not covered, and a restore
  brings back data of a held user that had been removed before the hold.
- The ledger and keys are in a separate database on the same PostgreSQL server here. A real deployment should put
  them on a separate server with its own backups; losing them loses the record of who was erased.
