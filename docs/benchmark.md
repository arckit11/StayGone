# The benchmark

10 scenarios × 3 modes × 20 seeds = **600 runs**, 500 fake users each, 50 deleted. At about 90 seconds a run that is
some 15 hours: two nights on a laptop.

**The full benchmark has not been run.** Until it has, quote no percentage from this project.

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
