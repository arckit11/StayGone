# Test your own app

You describe your app in one YAML file: the calls that create and delete a user, and the stores it keeps data in.
The runner then creates fake users through your app, deletes some, and reads every store to see what is left.
Your app needs no code changes. The file, the passwords and the data stay on your machine.

- [Before you start](#before-you-start)
- [Walkthrough: listmonk](#walkthrough-listmonk)
- [1. Mark the test environment](#1-mark-the-test-environment)
- [2. Describe your app](#2-describe-your-app)
- [3. Run it](#3-run-it)
- [Run it from the web app or CI](#run-it-from-the-web-app-or-ci)
- [Watch erased users in production](#watch-erased-users-in-production)
- [Limits](#limits)

## Before you start

You need Linux, Docker with Compose, JDK 21, Maven and Node.js, and a copy of this repository. The first `./pod`
command builds everything, which takes a few minutes.

Your app needs:

- a **test environment** you can lose. A run creates and deletes users there, and scenario 103 overwrites its
  database. Never point `pod test` at production.
- an **HTTP API with JSON bodies** that can create a user and delete one, using a fixed token, basic
  authentication or fixed headers.
- **stores the runner can reach** from your machine: PostgreSQL, Redis, MongoDB, Elasticsearch, S3, Qdrant,
  Chroma or Kafka. At least one must be PostgreSQL, Redis or MongoDB, to carry the test marker.

## Walkthrough: listmonk

[listmonk](https://github.com/knadh/listmonk) is an open-source mailing list app that was not built for this tool.
Its file is [examples/listmonk/pod.yaml](../examples/listmonk/pod.yaml). From the repository's root:

```sh
# Start it. Ports 46910 and 46911 must be free.
docker compose -f examples/listmonk/compose.yaml up -d

# Its API token is printed once, on the first start. Wait a few seconds, then:
export LISTMONK_TOKEN=$(docker compose -f examples/listmonk/compose.yaml logs app \
    | grep -o 'LISTMONK_ADMIN_API_TOKEN="[^"]*"' | cut -d'"' -f2)

# Mark its database as a test environment.
docker compose -f examples/listmonk/compose.yaml exec db psql -U listmonk -d listmonk -c \
    "CREATE TABLE proof_of_deletion_test_environment (marked_by text);
     INSERT INTO proof_of_deletion_test_environment VALUES ('me');"

./pod test --app examples/listmonk/pod.yaml
```

Scenarios 101 and 102 pass. Scenario 103 reports *Gone stays gone* broken: a backup taken before the deletion
brings the users back, and nothing in the app removes them again. Expect that from any app without a
[restore gate](#keeping-the-rules); it is not a fault peculiar to listmonk.

Remove it with `docker compose -f examples/listmonk/compose.yaml down -v`.

## 1. Mark the test environment

The runner refuses to run until you, the owner, have marked the stores. Every PostgreSQL store needs the marker
table with a row in it:

```sql
CREATE TABLE proof_of_deletion_test_environment (marked_by text);
INSERT INTO proof_of_deletion_test_environment VALUES ('your name');
```

With no PostgreSQL store, mark Redis (`SET proof_of_deletion_test_environment yes`) or MongoDB
(`db.createCollection("proof_of_deletion_test_environment")`).

## 2. Describe your app

Save a `pod.yaml` wherever you like. The runner sends passwords where the file says and runs its `restore`
commands, so use only a file you trust. `${NAME}` anywhere in a value is replaced by that environment variable, so
that passwords stay out of the file. A misspelt key is an error.

```yaml
name: shop                       # letters, digits, - and _

app:
  url: http://127.0.0.1:8080
  health: /health                # answers below 500 when the app is up; default /
  auth:                          # one of these two, or leave auth out
    bearer: ${SHOP_TOKEN}
    # user: admin
    # password: ${SHOP_PASSWORD}
  headers:                       # optional, sent with every call
    X-Tenant: test
  create:                        # one or more calls, in order, for each fake user
    - method: POST
      path: /api/users
      id: /data/id               # where the new user's ID is in the first reply, as a JSON pointer
      body:
        email: "{marker:email}@example.test"
        name: "{marker:name}"
    - method: POST               # more calls put the user's data in more places
      path: /api/users/{id}/tickets
      body: {subject: "{marker:subject}", text: "{marker:text}"}
  delete:                        # your app's own way of erasing a user
    method: DELETE
    path: /api/users/{id}
  status:                        # optional: how the app says a user is gone
    path: /api/users/{id}        # method is GET unless you say otherwise
    gone: [404]                  # the reply codes that mean "no such user"
  write:                         # optional, for scenario 102: changes an existing user
    method: PUT
    path: /api/users/{id}
    body: {email: "{marker:email}@example.test", name: "{marker:changed}"}

stores:                          # everywhere the app may keep a user's data; one of each type
  - type: postgres
    url: jdbc:postgresql://127.0.0.1:5432/shop
    user: shop
    password: ${SHOP_DB_PASSWORD}
    references:                  # tables that hold a user's ID and nothing else about them
      - list_members.user_id
  - type: redis
    url: redis://127.0.0.1:6379  # redis://:password@host:port if it needs one
    partial: true                # not every user is expected here, as with a cache

restore:                         # optional, for scenario 103; needs the postgres store
  store: postgres
  stop: [docker, compose, stop, app]     # run in this file's folder, so that nothing writes
  start: [docker, compose, start, app]   # during the restore
  image: postgres:16-alpine      # for pg_dump and psql: your server's version

watch:                           # optional; see "Watch erased users in production"
  keep: 30d
  find:
    - {store: postgres, table: users, column: email, by: email}
    - {store: redis, key: "user:{id}", by: id}
```

### Markers

`{marker:anything}` becomes a unique string such as `podm3f9c0a1b2d4e5f607182`. The runner finds a user by these,
so **put one in every field that holds personal data**, with a different name for each. A field you leave without
one is not checked. A marker is letters and digits, so a field that insists on a phone number or a date cannot
take one; give it any fixed value.

`{id}` becomes the user's ID, in paths and bodies.

### Stores

| Type | `url` | What is read |
|---|---|---|
| `postgres` | `jdbc:postgresql://host:port/db`, with `user` and `password` | every table outside the system schemas, and the columns in `references` |
| `redis` | `redis://[:password@]host:port` | every key and value |
| `mongodb` | `mongodb://…` | every document in every database but `admin`, `local` and `config` |
| `elasticsearch` | `http://host:port` | every index not starting with `.` |
| `s3` | `http://host:port`, with `user` and `password` as access and secret key | every version of every object |
| `qdrant` | `http://host:port` | every collection's payloads |
| `chroma` | `http://host:port` | every collection of the default database |
| `kafka` | `host:port` | every topic but Kafka's own, from the oldest record |

The runner must be able to read **all** of each: give it a user that can. A store you do not list is not checked,
and a report says which were.

A row that points at a user only by ID, such as a list membership, holds no marker. Name those columns in
`references` as `table.column`, or `schema.table.column`.

Before deleting anyone, the runner waits up to a minute for every store to show every user. A store that does not
is refused, because it could not show one gone. Mark a store `partial: true` if it rightly holds only some.

## 3. Run it

```sh
./pod test --app path/to/pod.yaml
```

| Option | Default | |
|---|---|---|
| `--scenario 101,102` | `all` your file allows | |
| `--users N`, `--delete N` | 50, 10 | fake users to create, and to erase |
| `--seed N` | 1 | the same seed picks the same users in the same order |
| `--fail-on-violation` | off | exit 1 if a rule is broken |

| Scenario | What happens | Needs |
|---|---|---|
| 101 | users are deleted, with nothing going wrong | |
| 102 | each is changed while, and just after, being deleted | `app.write` |
| 103 | the database is backed up, users are deleted, the backup is restored | `restore` |

The report names the rule, the store and the likely cause. It is also in `results/<name>-<time>/`. Exit status
is 0 if every run was valid, 1 with `--fail-on-violation` if a rule broke, 2 if a run was **invalid**.

An invalid run proves nothing either way and says why. The usual reasons:

| It says | Do this |
|---|---|
| `Refusing to run: …` | [mark the test environment](#1-mark-the-test-environment) |
| `Creating a user failed: … answered 401` | check the token or password |
| `The reply to … has no ID at …` | correct the `id` pointer of the first create call |
| `Baseline: these stores did not show every user` | a create call or a marker is missing, or the store is `partial` |
| `The write call was accepted for 0 of …` | check `app.write`; it must answer 2xx before the deletion |

### Keeping the rules

A broken *Gone stays gone* usually means something wrote after the deletion: a queued event, a slow request or a
restored backup. The guard libraries in [guard-java](../guard-java) and [guard-python](../guard-python) hold the
usual remedies: a ledger of erased IDs, a write that checks it afterwards, a filter for event consumers, and a
restore gate. The sample app and its indexer use them.

## Run it from the web app or CI

Start the server with `./pod server` and sign up at <http://127.0.0.1:47080>. Add an app and a test
environment, add a runner, and run the command it shows with your file added:

```sh
./pod agent --server http://127.0.0.1:47080 --register TOKEN --app path/to/pod.yaml
```

The environment then offers the scenarios your file allows. Later, start the runner again with
`./pod agent --app path/to/pod.yaml`.

In CI you can either run `./pod test --app pod.yaml --fail-on-violation` in the job, which needs no server, or ask
a server whose runner is already online. For the second, make a token under **Settings → Check every pull request** and use the
[GitHub action](../ci/action.yml):

```yaml
- uses: OWNER/REPOSITORY/ci@REF          # this repository, at a commit you chose
  with:
    server: https://pod.example.com      # reachable from the CI machine; use https
    token: ${{ secrets.POD_TOKEN }}
    scenarios: 101,102,103
```

Any other CI can call the script: `POD_SERVER=… POD_TOKEN=… python3 ci/pod_ci.py --scenarios 101,102,103`. It
fails the job when a rule breaks (1) and when nothing was proved (2).

## Watch erased users in production

Watch mode only reads. It looks for users you have really erased and says if one is back. It needs the `watch`
and `stores` sections; give it database users that can only read.

```sh
./pod watch add --app pod.yaml id=4711 email=someone@example.com
./pod watch add --app pod.yaml --from erased.csv    # first line names the columns: id,email
./pod watch run --app pod.yaml                      # once: exit 1 if one is back, 2 if a store was unreadable
./pod watch run --app pod.yaml --every 3600 --send  # hourly, and tell the server
```

Each `find` entry is one place to look, `by` one of the identifiers you give:

| Store | Keys |
|---|---|
| `postgres` | `table`, `column` |
| `redis` | `key`, containing `{id}` or whatever `by` names |
| `mongodb` | `collection` as `database.collection`, `field` |
| `elasticsearch` | `index`, `field` (a keyword field) |
| `s3` | `bucket`, `prefix`, containing `{id}` or whatever `by` names |
| `qdrant`, `chroma` | `collection`, `field` |

Kafka cannot be watched: a log keeps what was written until retention ends.

The list is itself a record about people. It stays on your machine, in `~/.pod` (or `$POD_HOME`),
readable only by you, and entries leave it after `keep` (such as `30d` or `12h`). With `--send`, the server gets
only a keyed hash of each user, the store and the result. For `--send`, register a runner first, with the
`agent --register` command above, and stop it once it says it is registered. A production environment accepts
watch results and no test runs.

Webhooks under **Settings → Alert me when** are told when a user is found again.

## Limits

- One store of each type, and one `write` and `delete` call.
- No login flows, cookies or form-encoded APIs.
- Elasticsearch, Qdrant and Chroma must accept requests without authentication.
- `restore` covers PostgreSQL only, on Linux, over a plain connection. It overwrites the database with the backup
  taken moments before, so nothing else should be writing to that environment.
- If the runner is stopped during scenario 103, check that your app is running again. A runner killed outright
  (`kill -9`, a power cut) cannot restart it: run your `start` command yourself, and delete `backup.sql` from the
  run's folder.
- *Nobody else is touched* compares the other users' records exactly. An app that changes them by itself, such as
  a last-seen time, will be reported.
- Scenarios 1 to 10 need the sample app's test hooks and cannot run against yours.
- A pass says that these stores showed nothing, in these scenarios, at the times the runner looked. It is not
  proof that no copy exists, and not a claim of legal compliance.
