"""Precision and recall on the labelled schemas: the rules alone, and the rules with the model deciding what they
leave unclear. Only names and types are available here, with no sample values. Writes results.md."""
import json
import sys
from pathlib import Path

here = Path(__file__).parent
sys.path.insert(0, str(here.parent))

from model import Model, describe   # noqa: E402
from parse import parse             # noqa: E402
from rules import classify          # noqa: E402


class Score:
    def __init__(self):
        self.right = self.wrong = self.missed = 0

    def add(self, predicted, actual):
        self.right += predicted and actual
        self.wrong += predicted and not actual
        self.missed += actual and not predicted

    def cells(self):
        precision = self.right / max(self.right + self.wrong, 1)
        recall = self.right / max(self.right + self.missed, 1)
        return f"{precision:.0%} | {recall:.0%}"


def main():
    labels = json.loads((here / "labels.json").read_text())
    model = Model()
    totals = {"rules": Score(), "both": Score()}
    rows, mistakes = [], {"missed": [], "wrong": []}
    unclear_total = added_right = added_wrong = columns_total = personal_total = 0
    for schema, tables in labels.items():
        parsed = parse((here / "schemas" / (schema + ".schema")).read_text())
        fields = [(table, column, kind) for table, columns in parsed.items() for column, kind in columns.items()]
        verdicts = [classify(table, column, kind)[0] for table, column, kind in fields]
        unclear = [i for i, verdict in enumerate(verdicts) if verdict == "unclear"]
        scores = dict(zip(unclear, model.scores([describe(fields[i][0], fields[i][1]) for i in unclear])))
        here_ = {"rules": Score(), "both": Score()}
        personal = 0
        for i, (table, column, _) in enumerate(fields):
            actual = column in tables.get(table, [])
            by_rules = verdicts[i] == "personal"
            by_model = scores.get(i, -1) > 0
            personal += actual
            added_right += by_model and actual
            added_wrong += by_model and not actual
            for score in (here_, totals):
                score["rules"].add(by_rules, actual)
                score["both"].add(by_rules or by_model, actual)
            if actual and not (by_rules or by_model):
                mistakes["missed"].append(f"{schema}.{table}.{column}")
            if not actual and (by_rules or by_model):
                mistakes["wrong"].append(f"{schema}.{table}.{column}" + ("" if by_rules else " (model)"))
        columns_total += len(fields)
        personal_total += personal
        unclear_total += len(unclear)
        rows.append(f"| {schema} | {len(fields)} | {personal} | {here_['rules'].cells()} | {here_['both'].cells()} |")

    report = [
        "| Schema | Columns | Personal | Rules: precision | Rules: recall | With model: precision | With model: recall |",
        "|---|---|---|---|---|---|---|",
        *rows,
        f"| **All** | **{columns_total}** | **{personal_total}** | **{totals['rules'].cells().replace(' | ', '** | **')}** "
        f"| **{totals['both'].cells().replace(' | ', '** | **')}** |",
        "",
        f"The rules left {unclear_total} columns unclear. Of those the model picked {added_right + added_wrong}: "
        f"{added_right} rightly and {added_wrong} wrongly.",
    ]
    (here / "results.md").write_text("\n".join(report) + "\n")
    (here / "mistakes.json").write_text(json.dumps(mistakes, indent=1) + "\n")
    print("\n".join(report))


if __name__ == "__main__":
    main()
