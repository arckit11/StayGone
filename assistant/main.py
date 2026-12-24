"""Suggests which fields hold personal data. Reads fields with sample values on stdin and writes suggestions.

It runs beside the stores, in a container with no network. Samples are used here and are not part of the output.
The model is off unless asked for: on the labelled schemas it raised two false alarms for each field it found
(docs/mapping-results.md).
"""
import json
import sys

from masking import mask
from rules import classify


def suggest(fields: list[dict], use_model: bool = False) -> list[dict]:
    suggestions, unclear = [], []
    for field in fields:
        verdict, category = classify(field["table"], field["field"], field.get("type", ""), field.get("samples"))
        found = {"store": field["store"], "table": field["table"], "field": field["field"]}
        if verdict == "personal":
            suggestions.append(found | {"category": category, "source": "rules", "score": 1.0})
        elif verdict == "unclear":
            unclear.append((found, field))
    if use_model and unclear:
        from model import Model, describe
        shapes = [[mask(value) for value in field.get("samples", [])[:3]] for _, field in unclear]
        scores = Model().scores([describe(field["table"], field["field"], shape)
                                 for (_, field), shape in zip(unclear, shapes)])
        for (found, _), score in zip(unclear, scores):
            if score > 0:
                suggestions.append(found | {"category": "", "source": "model", "score": round(score, 3)})
    return suggestions


if __name__ == "__main__":
    request = json.load(sys.stdin)
    json.dump({"suggestions": suggest(request["fields"], request.get("useModel", False))}, sys.stdout)
