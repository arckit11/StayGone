"""A small deterministic embedding: hashed bag of words, normalised.

It needs no model download and gives the same vector every run, which is all deletion testing needs: whether a
point is there does not depend on how good the search is. The AI leak test (release 0.3) will need a real model.
"""
import hashlib
import math
import re

SIZE = 256


def embed(text: str) -> list[float]:
    vector = [0.0] * SIZE
    for word in re.findall(r"\w+", text.lower()):
        digest = hashlib.sha256(word.encode()).digest()
        vector[int.from_bytes(digest[:4], "big") % SIZE] += 1.0 if digest[4] & 1 else -1.0
    norm = math.sqrt(sum(value * value for value in vector))
    if norm == 0:
        vector[0] = norm = 1.0
    return [value / norm for value in vector]
