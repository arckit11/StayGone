"""A small local embedding model (bge-small-en-v1.5, about 70 MB, on the CPU). No paid service and no API key."""
import functools

SIZE = 384
MODEL = "BAAI/bge-small-en-v1.5"


@functools.cache
def model():
    from fastembed import TextEmbedding
    return TextEmbedding(MODEL, cache_dir="/models", threads=2)


def embed_many(texts: list[str]) -> list[list[float]]:
    return [vector.tolist() for vector in model().embed(texts)]


def embed(text: str) -> list[float]:
    return embed_many([text])[0]
