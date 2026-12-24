"""Reduces a schema file to {table: {column: type}}: Rails schema.rb, Prisma, or SQL DDL."""
import re

SKIPPED_TABLES = re.compile(r"^(ar_internal_metadata|schema_migrations|_prisma_migrations)$")


def parse(text: str) -> dict[str, dict[str, str]]:
    if re.search(r'^\s*create_table\s+"', text, re.M):
        tables = _rails(text)
    elif re.search(r"^model\s+\w+\s*\{", text, re.M):
        tables = _prisma(text)
    else:
        tables = _sql(text)
    return {table: columns for table, columns in tables.items() if columns and not SKIPPED_TABLES.match(table)}


def _rails(text):
    tables, current = {}, None
    for line in text.splitlines():
        table = re.match(r'\s*create_table\s+"(\w+)"', line)
        if table:
            current = tables.setdefault(table[1], {})
            if "id: false" not in line:
                current["id"] = "integer"
            continue
        column = re.match(r'\s*t\.(\w+)\s+"(\w+)"', line)
        if current is not None and column and column[1] not in ("index", "check_constraint", "unique_constraint"):
            current[column[2]] = column[1]
        elif re.match(r"\s*end\s*$", line):
            current = None
    return tables


def _prisma(text):
    models = set(re.findall(r"^model\s+(\w+)\s*\{", text, re.M))
    tables = {}
    for name, body in re.findall(r"^model\s+(\w+)\s*\{(.*?)^\}", text, re.M | re.S):
        columns = tables.setdefault(name, {})
        for line in body.splitlines():
            field = re.match(r"\s*(\w+)\s+(\w+)(\[\])?\??", line)
            # A field whose type is another model is a relation, not a column.
            if field and not line.strip().startswith(("//", "@@")) and field[2] not in models:
                columns[field[1]] = field[2]
    return tables


def _sql(text):
    tables = {}
    text = re.sub(r"--[^\n]*", "", text)
    pattern = re.compile(r"CREATE TABLE\s+(?:IF NOT EXISTS\s+)?([\w.\"\[\]`]+)\s*\((.*?)\)\s*"
                         r"(?:;|PARTITION BY|INHERITS|WITH\s*\(|ENGINE)", re.I | re.S)
    for match in pattern.finditer(text):
        name = re.sub(r'["\[\]`]', "", match[1]).split(".")[-1]
        columns = {}
        depth, part, parts = 0, "", []
        for character in match[2]:
            depth += character == "("
            depth -= character == ")"
            if character == "," and depth == 0:
                parts.append(part)
                part = ""
            else:
                part += character
        for definition in parts + [part]:
            words = definition.split()
            if len(words) < 2 or words[0].upper() in ("CONSTRAINT", "PRIMARY", "FOREIGN", "UNIQUE", "CHECK",
                                                      "EXCLUDE", "KEY", "LIKE"):
                continue
            name_ = words[0].strip('"[]`')
            if re.match(r"^\w+$", name_):   # the rest of a wrapped default value is not a column
                columns[name_] = words[1]
        if not re.search(r"_(p?\d{4}(_\d{2})?)$", name):   # partitions repeat their parent's columns
            tables[name] = columns
    return tables
