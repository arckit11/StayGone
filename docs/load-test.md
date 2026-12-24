# Load test

The plan's load: 50 runs at once, each sending 100 events a second to the server.
[`loadtest/events.js`](../loadtest/events.js) makes 50 runners with k6, each registering its own key and signing its
requests as a real runner does, each sending two batches of 50 events a second.

```bash
./pod server
./loadtest/run.sh                          # 60 seconds, about 300,000 events
RUNS=10 SECONDS_=20 ./loadtest/run.sh      # smaller
```

It adds a "Load test" workspace and its events to the server's database.

## Result, 25 December 2026

One laptop (AMD Ryzen 7 7445HS, 12 threads), with k6, the server (512 MB) and PostgreSQL (256 MB) all on it.

| | |
|---|---|
| Events sent and stored | 300,000 of 300,000 |
| Rate | 4,939 events a second |
| Failed requests | 0 of 6,305 |
| Time to accept a batch of 50 | median 12.8 ms, 95th percentile 27.5 ms, slowest 533 ms |

## What this does not show

- A minute, not hours: nothing about a database that has grown large, or old partitions.
- One server with no network between it and the runners.
- Only the sending of events. Not many people watching live screens at once, nor many workspaces.
