"""Downloads the labelled schemas, each at the commit it was labelled at. They are read, never run, and are not
kept in this repository: they belong to their projects."""
import json
import urllib.request
from pathlib import Path

here = Path(__file__).parent
(here / "schemas").mkdir(exist_ok=True)
for source in json.loads((here / "sources.json").read_text()):
    target = here / "schemas" / (source["name"] + ".schema")
    if not target.exists():
        url = f"https://raw.githubusercontent.com/{source['repo']}/{source['commit']}/{source['path']}"
        with urllib.request.urlopen(url, timeout=60) as response:
            target.write_bytes(response.read())
        print("fetched", source["name"])
