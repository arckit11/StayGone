# Mapping assistant: precision and recall

Measured on 24 December 2026 on the schemas of ten open-source applications: 4,315 columns, of which 362 were
labelled as personal data.

| Schema | Columns | Personal | Rules: precision | Rules: recall | With model: precision | With model: recall |
|---|---|---|---|---|---|---|
| lobsters | 346 | 34 | 100% | 24% | 44% | 79% |
| listmonk | 131 | 12 | 89% | 67% | 52% | 100% |
| umami | 259 | 23 | 100% | 13% | 70% | 70% |
| documenso | 554 | 56 | 79% | 41% | 49% | 91% |
| plausible | 288 | 25 | 75% | 24% | 47% | 72% |
| chinook | 64 | 27 | 100% | 63% | 89% | 93% |
| pagila | 94 | 16 | 100% | 81% | 64% | 100% |
| linkwarden | 196 | 23 | 89% | 35% | 55% | 91% |
| chatwoot | 1301 | 71 | 69% | 34% | 31% | 96% |
| mastodon | 1082 | 75 | 74% | 27% | 39% | 76% |
| **All** | **4315** | **362** | **82%** | **36%** | **44%** | **86%** |

*Precision* is the share of suggested columns that are personal. *Recall* is the share of personal columns that
were suggested. "Rules" counts a column the rules leave unclear as not personal. "With model" lets the small local
model (BAAI/bge-small-en-v1.5, nearest labelled examples) decide those columns.

## Decision: the model is off by default

The plan says to keep the model "only if it finds more fields without many false alarms". It does find more: 181
personal columns the rules left unclear. It also raised 366 false alarms doing it, about two for each column found.
That is many, so the assistant runs on rules alone unless asked for the model (`./pod map --model`).

This is a judgement about review effort. Someone who would rather reject two suggestions than miss one column
should turn the model on: recall goes from 36% to 86%.

## What goes wrong

- The rules miss most personal data that is not named for what it is: 36% recall overall, and 13% on the worst
  schema. A list from the rules alone is a starting point, not a data map. A person has to read the rest.
- The model's false alarms are mostly columns like `token`, `expires`, `timestamp` and `last_update`, and
  `name` on things that are not people.
- With both, 51 personal columns are still missed, among them ones called `added_by`, `description` and `data`.

The full lists are in [mistakes.json](../assistant/eval/mistakes.json).

## On the sample app

Run against the live stores, with sample values, `./pod map` suggests 3 of 42 fields: name, email and phone in the
`users` table. It misses the ticket text in every store that holds a copy of it. With `--model` it suggests 16,
including the ticket text in PostgreSQL, Kafka, Qdrant, MongoDB, Elasticsearch, S3 and Chroma. For an app like this
one, where the personal data that matters is free text copied into many stores, the model is worth its false alarms.

This is one small app written alongside the assistant, so it is an illustration and not part of the measurement.

## How far to trust these numbers

- **One person's labels, and not a person's.** The labels were written by Claude, the AI model that also wrote the
  assistant, and have not been checked by anyone else. Spot-check [labels.json](../assistant/eval/labels.json)
  against [the definition](../assistant/eval/LABELLING.md) before relying on the figures.
- **Written before the schemas were seen.** The rules, the model's examples and the labelling definition were
  fixed before any schema was downloaded, and the schemas were scored once. Nothing was tuned afterwards. SHA-256
  at the time:
  - `rules.py` 27cb435bb65905dfd5db214603191e5610655fa06350a63ab2e6814968b700d6
  - `prototypes.py` 3dcdab33ebdb1227a0fd82cf4db2c91732eef418c6a03ddc0b95e87c16d83787
  - `model.py` 5e0a2177e69a6f1efbda7e71ccec63c28078a7543ae292954ec4c53818290a38
  - `LABELLING.md` f0c9bdf2bfd426a2909d977a780536f45f1d20e5eb2cc8d5d9a565ea41ed1d4f
- **Names and types only.** Schema files have no rows, so no sample values were used. Against live stores the
  assistant also sees samples, which the rules check for email addresses and phone numbers and the model sees
  masked. These figures say nothing about how much that helps.
- **Known applications.** These are popular projects, and the model that wrote the rules may have seen their
  schemas in training, even though it did not look at them while writing.

## Run it again

```sh
python3 assistant/eval/fetch.py
docker run --rm --network none --user "$(id -u):$(id -g)" -e PYTHONDONTWRITEBYTECODE=1 \
  -v "$PWD/assistant:/srv/assistant" -w /srv/assistant/eval pod-indexer python evaluate.py
```
