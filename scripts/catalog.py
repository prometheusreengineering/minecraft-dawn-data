#!/usr/bin/env python3
"""Takes Dawn's catalog out of a sanitized recording: catalog.py <published.jsonl> <catalog.json>

Writes a JSON object of the catalog's entries by cosmetic id, as Dawn sent them.
"""
import json
import sys


def main(recording, out):
    catalog = {}
    with open(recording, encoding="utf-8") as f:
        for line in map(json.loads, f):
            if line.get("method") == "GET" and line.get("path", "").startswith("/v2/cosmetics/catalog"):
                catalog.update({item["id"]["value"]: item for item in line["body"]["items"]})
    if not catalog:
        sys.exit(f"{recording} has no catalog")
    with open(out, "w", encoding="utf-8") as f:
        json.dump(catalog, f)
    print(f"{len(catalog)} cosmetics in Dawn's catalog")


if __name__ == "__main__":
    main(*sys.argv[1:])
