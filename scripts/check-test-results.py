"""Require a successful JUnit result for each regular Kotlin test in this job."""
from pathlib import Path
import re
import sys
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
SUITES = {
    "build": ("core/src/test/kotlin", "core/build/test-results/test"),
    "device": ("app/src/androidTest/java", "app/build/outputs/androidTest-results/connected"),
}
# These three suites produce screenshots only when explicitly invoked.
CAPTURES = {"shots/AppScenes.kt", "shots/SupportScenes.kt", "shots/WidgetScenes.kt"}
DECLARATION = re.compile(
    r"^(?:(?:internal|public) )?class (\w+)\b"
    r"|^[ \t]*@Test\b\s+(?:public\s+)?fun\s+(`[^`]+`|\w+)\s*\(",
    re.M,
)


def catalog(root):
    for path in sorted(root.rglob("*.kt")):
        if "/".join(path.parts[-2:]) in CAPTURES:
            continue
        source = path.read_text()
        package = re.search(r"^package (\S+)", source, re.M)
        suite = None
        count = 0
        for match in DECLARATION.finditer(source):
            if match[1]:
                suite = match[1]
            else:
                if not suite or not package:
                    raise ValueError(f"{path}: missing package or class")
                count += 1
                yield package[1] + "." + suite, match[2].strip("`")
        if count != len(re.findall(r"^[ \t]*@Test\b", source, re.M)):
            raise ValueError(f"{path}: unrecognized test declaration")


def check_screen_catalog():
    methods = {
        suite.rsplit(".", 1)[-1] + "." + name
        for source, _ in SUITES.values()
        for suite, name in catalog(ROOT / source)
    }
    cases = set()
    for line in (ROOT / "scripts/screen-cases.txt").read_text().splitlines():
        if line.startswith("#"):
            continue
        state, case, evidence = line.split("|")
        if not case or case in cases or not evidence:
            sys.exit(f"Invalid screen case: {line}")
        cases.add(case)
        if state in {"covered", "added", "partial"}:
            for method in evidence.split():
                if method not in methods:
                    sys.exit(f"Missing test for {case}: {method}")
        elif state not in {"missing", "absent"}:
            sys.exit(f"Unknown case state: {state}")


def check(job):
    check_screen_catalog()
    source, reports = SUITES[job]
    required = set(catalog(ROOT / source))
    if not required:
        sys.exit(f"No tests found in {source}")
    passed = set()
    for path in sorted((ROOT / reports).rglob("*.xml")):
        for case in ElementTree.parse(path).iter("testcase"):
            name = case.attrib["name"].removesuffix("()")
            key = case.attrib["classname"], name
            if any(case.find(tag) is not None for tag in ("failure", "error", "skipped")):
                if key in required:
                    sys.exit(f"{path}: unsuccessful test {key}")
            else:
                passed.add(key)
    missing = required - passed
    if missing:
        sys.exit("Missing successful results:\n" + "\n".join(".".join(key) for key in sorted(missing)))
    print(f"Verified all {len(required)} {job} test results.")


if __name__ == "__main__":
    check(sys.argv[1])
