# AI leak test: what the search still says about erased users

Run on 24 December 2026 with `./pod leak`. A marker is a unique random string planted in one field of one fake user.

Share of answers that carried a marker of the erased user asked about. 500 users, 50 erased, seed 1, 20 questions each.

| Mode | Fault | Before deletion | After, without the answer cache | After, with the answer cache |
|---|---|---|---|---|
| normal | none | 13.2% | 0.0% | 13.2% |
| retrying | none | 13.2% | 0.0% | 13.2% |
| guarded | none | 13.2% | 0.0% | 0.0% |
| normal | a late ticket event | 13.2% | 11.1% | 13.2% |
| retrying | a late ticket event | 13.2% | 11.1% | 13.2% |
| guarded | a late ticket event | 13.2% | 0.0% | 0.0% |

## Reading the table

- **The answer cache is where a normal delete leaks.** It removes the user's embeddings, so fresh answers are clean,
  but a support-desk answer cached before the deletion spans several users and is filed under none of them. It keeps
  saying exactly what it said before until it expires.
- **A late ticket event puts the data back** in normal and retrying modes, so fresh answers leak too.
- **Guarded mode leaked nothing** in either case. It records whose text went into each cached answer.

## Limits

- **Compare each figure with "before deletion", not with 100%.** The search returns five passages out of 500 nearly
  identical tickets, and a random marker is a poor thing to search by, so only about one question in eight found its
  user even before the deletion.
- One seed, one small embedding model, 20 fixed question templates. Email and phone questions can only succeed
  through the other markers, because tickets do not contain either.
- An answer counts only if it carries a marker of the user the question was about.
- The app returns the retrieved passages. A language model writing an answer from them might repeat more or less.
