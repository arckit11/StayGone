# The benchmark

The full benchmark is 10 scenarios × 3 modes × 20 seeds = **600 runs**, 500 fake users each, 50 deleted. So far it has
been run with **10 seeds, 300 runs**, on 25 December 2026, with the four core stores on one laptop. It took about four
hours. All 300 results are valid; one further attempt timed out and was made again.

## Results with 10 seeds

Runs out of 10 per scenario. "Came back" means erased users' data was found again after the app called the deletion
complete. "Rule broke" counts runs that broke any deletion rule.

| Scenario | Normal | Retrying | Guarded |
|---|---|---|---|
| 1 Late event | 10 came back | 10 came back | 0 |
| 2 Kafka replay | 10 came back | 10 came back | 0 |
| 3 Slow reader refills the cache | 10 came back | 10 came back | 0 |
| 4 Engine killed after each step | 10 rule broke | 10 rule broke | 0 |
| 5 Reply to a delete lost | never reported complete | 10 rule broke | 0 |
| 6 Store unreachable | never reported complete, data left | 10 rule broke | 0 |
| 7 Dead letter retried | 10 came back | 10 came back | 0 |
| 8 Backup restored | 10 came back | 10 came back | 0 |
| 9 Model migration | 10 came back | 10 came back | 0 |
| 10 Legal hold halfway | 10 rule broke | 10 rule broke | 0 |
| **All: data came back** | **60 of 100** | **60 of 100** | **0 of 100** |
| **All: a rule broke** | **80 of 100** | **100 of 100** | **0 of 100** |

- Each scenario gave the same outcome with every seed, so the coverage is ten scenarios, not a hundred.
- 0 of 100 does not mean never: the 95% interval reaches about 4%, and 28% for one scenario's 0 of 10.
- A guarded deletion took a median 1.6 s to be reported complete, against 0.1 s for normal (11.4 s against 0.1 s for
  the late event). The median search took 83 ms guarded and 81 ms normal.

## Running it

```bash
POD_STORES=core ./pod bench                      # all of it, going on from wherever it stopped
POD_STORES=core ./pod bench --max-minutes 420    # one night's worth; start no run after 7 hours
./pod bench --seeds 2 --scenario 1,2             # a small part, to see that it works
```

Every run is saved under `results/bench` (`--out` changes it), and `benchmark.md` there is rewritten after each one.
Running the same command again makes only the runs that have no valid result. Stop it with Ctrl-C at any time: the run
in progress is lost, the rest are kept.

## How to read it

- **Rates count runs, not users.** The users of one run share its timing and tend to fail together, so 50 users coming
  back in one run is one observation, not fifty.
- Each rate has a **95% Wilson interval**. 20 of 20 runs means "somewhere from 84% to 100%", not "always"; 0 of 20
  means "0% to 16%", not "never".
- An **invalid** run proves nothing. It is counted, left out of the rates, and made again.
- **Median ms of a search** is the time of an ordinary request that fills the answer cache, taken before anything is
  deleted. Comparing `guarded` with `normal` shows what the guard costs users who delete nothing. It is measured on one
  laptop with 16 requests at once, so compare modes and do not quote it as a latency figure.
- **Median s to complete** is from asking for a deletion until the app calls it complete.
- **Not measured:** how long a returned copy stayed readable before a guard removed it. The runner reads the stores at
  set points, not continuously.

Publish the guarded mode's failures with the rest. The report lists them under their own heading.
