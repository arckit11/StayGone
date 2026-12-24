# Install and finish a first run

The aim is a first result within 30 minutes of cloning. **This has not yet been timed with someone new to the
project**; if you are that person, note where you got stuck.

## What you need

- Linux
- Java 21 JDK and Maven
- Node 24 (22 will do)
- Docker with the Compose plugin, usable without `sudo`
- About 4 GB of free memory, and a few GB of disk for images

```bash
./pod doctor        # says everything that is missing, at once
```

## Build and start

```bash
./pod build                       # compiles, tests, builds the web app and the images; the first time downloads much
./pod server                      # http://127.0.0.1:47080
```

## A first run

1. Open http://127.0.0.1:47080 and create an account.
2. **App setup:** add an app (any name), then an environment of kind **test**, then a runner.
3. Copy the command it shows and run it in a terminal, with `POD_STORES=core` in front so that only PostgreSQL, Kafka,
   Redis and Qdrant are started:

   ```bash
   POD_STORES=core ./pod agent --server http://127.0.0.1:47080 --register TOKEN
   ```

4. **Scenarios:** leave "Late event" and "Normal" chosen, and press **Start run**.
5. **Live run** shows each store as the runner reads it. When it ends, **See the cause** says what came back and why.

The same without the server:

```bash
./pod run --stores core --scenario 1 --mode normal --users 100 --delete 20
```

## Test your own app instead

Describe it in one file; see [connect.md](connect.md).

## Stop

Ctrl-C the agent, then `./pod down`.

## If something goes wrong

| What you see | Why |
|---|---|
| A port is already in use | The stack uses 46xxx and 47xxx on 127.0.0.1. Stop what holds them. If nothing is listening there, a passing outgoing connection borrowed the number: try again. |
| The run stays "Waiting" | No agent is running, or it is offline. **App setup** shows which. |
| The run "proves nothing" | A probe could not see a user before deleting, or the fault was not felt. The run says which. |
| The machine slows to a crawl | Use `POD_STORES=core`, and run one thing at a time. |

## On a cluster

The server, not the runner, has a [Helm chart](../deploy/helm/proof-of-deletion). No image is published, so build one
and push it to your own registry first:

```bash
./pod build
docker tag pod-server REGISTRY/pod-server:1.0.0 && docker push REGISTRY/pod-server:1.0.0
helm install staygone deploy/helm/proof-of-deletion \
    --set image.repository=REGISTRY/pod-server \
    --set database.ownerPassword=… --set database.appPassword=…
```

Read [security.md](security.md) before putting it where others can reach it.
