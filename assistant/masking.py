"""Keeps a value's shape and drops its content, so that the model sees what a value looks like and not what it is."""


def mask(value: str) -> str:
    return "".join("9" if c.isdigit() else "A" if c.isupper() else "a" if c.isalpha() else c for c in value[:24])
