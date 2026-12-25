#!/usr/bin/env python3
"""Convert the iOS string catalog to the l10n resources that core reads.

Usage: python3 scripts/generate-l10n.py PATH/TO/Localizable.xcstrings
Android-only strings live in en-<area>.json and are never touched here.
"""
import json
import pathlib
import sys

OUT = pathlib.Path(__file__).resolve().parent.parent / "core/src/main/resources/l10n"


def forms(node):
    return {name: value["stringUnit"]["value"] for name, value in node["plural"].items()}


def convert(entry):
    if "variations" in entry:
        plural = forms(entry["variations"])
        return plural if len(plural) > 1 else plural["other"]
    text = entry["stringUnit"]["value"]
    if "substitutions" not in entry:
        return text
    parts = {name: {"arg": part["argNum"], **forms(part["variations"])} for name, part in entry["substitutions"].items()}
    return {"value": text, "parts": parts}


def main():
    strings = json.loads(pathlib.Path(sys.argv[1]).read_text(encoding="utf-8"))["strings"]
    for language in ("ja", "en"):
        table = {}
        for key, item in strings.items():
            entry = item.get("localizations", {}).get(language)
            if entry is None:
                continue
            value = convert(entry)
            # Japanese keys are their own text; keep only the exceptions.
            if language == "en" or value != key:
                table[key] = value
        text = json.dumps(dict(sorted(table.items())), ensure_ascii=False, indent=1)
        (OUT / f"{language}.json").write_text(text + "\n", encoding="utf-8")


main()
