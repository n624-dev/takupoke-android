"""Index parser diagnostics and explicit test references without opening documents."""
from collections import defaultdict
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
CORE = ROOT / "core/src/main/kotlin/jp/n624/takupoke/core"
APP = ROOT / "app/src/main/java/jp/n624/takupoke/android"
# Grid input is limited to 4096 UTF-8 bytes before its unchanged glyph strings
# are joined. A box's right edge is itself selected from the vertical rules.
GUARDS = {"b375", "b379"}


def references(roots):
    result = defaultdict(list)
    for base in roots:
        for path in sorted(base.rglob("*.kt")):
            for line, source in enumerate(path.read_text().splitlines(), 1):
                if source.lstrip().startswith(("//", "*", "/*")):
                    continue
                for code in re.findall(r"\bBranch\.(b\d+)\b", source):
                    result[code].append(f"{path.name}:{line}")
    return result


def main():
    source = (CORE / "pdf/PDFParseError.kt").read_text()
    enum = source.split("enum class Branch {", 1)[1].split(";", 1)[0]
    declared = re.findall(r"\bb\d+\b", enum)
    sites = references((CORE, APP))
    tests = references((ROOT / "core/src/test", ROOT / "app/src/androidTest"))
    if not sites or len(declared) != len(set(declared)) or not sites.keys() <= set(declared):
        sys.exit("Inconsistent PDF diagnostic declarations")
    for code in sorted(sites):
        evidence = ", ".join(tests.get(code, [])) or "defensive guard"
        print(f"R{code[1:]} | {', '.join(sites[code])} | {evidence}")
    missing = sites.keys() - tests.keys()
    if missing != GUARDS:
        sys.exit(f"Review PDF diagnostics without direct test references: {sorted(missing ^ GUARDS)}")
    print(f"{len(sites)} active diagnostics, {len(sites.keys() & tests.keys())} named in tests")


if __name__ == "__main__":
    main()
