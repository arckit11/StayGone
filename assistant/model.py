"""A small local model for the fields the rules leave unclear: which examples is this one most like?

A field is personal if it is, on average, closer to its three nearest personal examples than to its three nearest
others. The threshold is zero and has not been tuned.
"""
import functools

from fastembed import TextEmbedding

from prototypes import NOT_PERSONAL, PERSONAL
from rules import words

MODEL = "BAAI/bge-small-en-v1.5"
NEAREST = 3


def describe(table: str, name: str, samples: list[str] | None = None) -> str:
    text = f"table {' '.join(words(table))}, column {' '.join(words(name))}"
    if samples:
        text += ", looks like " + " | ".join(samples[:3])
    return text


class Model:
    def __init__(self):
        self._model = TextEmbedding(MODEL, cache_dir="/models", threads=2)

    @functools.cached_property
    def _examples(self):
        return (self._embed([describe(*example) for example in PERSONAL]),
                self._embed([describe(*example) for example in NOT_PERSONAL]))

    def _embed(self, texts):
        return list(self._model.embed(texts))

    def scores(self, descriptions: list[str]) -> list[float]:
        """Above zero means more like personal data than not."""
        personal, other = self._examples

        def closeness(vector, examples):
            return sum(sorted((float(vector @ example) for example in examples), reverse=True)[:NEAREST]) / NEAREST

        return [closeness(vector, personal) - closeness(vector, other) for vector in self._embed(descriptions)]
