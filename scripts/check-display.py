"""Check display resources and screen date formatting without starting Android."""
import json
from pathlib import Path
import re
import sys
from xml.etree import ElementTree

ROOT = Path(__file__).resolve().parents[1]
CORE = ROOT / "core/src/main"
APP = ROOT / "app/src/main"
JAPANESE = re.compile(r"[\u3040-\u30ff\u3400-\u9fff]")
SPELLING = re.compile(r"\b(?:colour\w*|analys(?:e|ed|es|ing|er|ers))\b", re.I)
# Workbook labels must remain searchable as printed.
QUOTES = {
    "「全」の一部または全部を確認してください。%@。": ("全",),
    "「全」の対象クラスを確認し、この行に入力してください。": ("全",),
    "「時間割変更」シートが見つからないか、重複しています。": ("時間割変更",),
    "必要な見出し（学 年・学科・クラス・月日）がないか、見出しが重複しています。": ("学 年", "学科", "クラス", "月日"),
    "一覧タブの「デンパポータル ファイル一覧」を開き、学校アカウントでサインインします。一覧がまだない場合は、先に「2. データを取得する」を行います。":
        ("デンパポータル ファイル一覧",),
}


def unique(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"duplicate key {key!r}")
        result[key] = value
    return result


def forms(entry):
    if isinstance(entry, str):
        yield entry
    elif set(entry) == {"value", "parts"}:
        yield entry["value"]
        for part in entry["parts"].values():
            if set(part) != {"arg", "one", "other"} or type(part["arg"]) is not int or part["arg"] < 1:
                raise ValueError(f"invalid substitution {part}")
            yield part["one"]
            yield part["other"]
    elif set(entry) == {"one", "other"}:
        yield entry["one"]
        yield entry["other"]
    else:
        raise ValueError(f"invalid plural {entry}")


def check_text(path, key, value, english):
    if not isinstance(value, str) or not value.strip() and key.strip():
        yield f"{path.name}: blank text for {key}"
    elif english:
        for label in QUOTES.get(key, ()):
            value = value.replace(label, "")
        if JAPANESE.search(value) or SPELLING.search(value):
            yield f"{path.name}: check English translation for {key}: {value}"


def resources():
    folder = CORE / "resources/l10n"
    for path in sorted(folder.glob("*.json")):
        try:
            entries = json.loads(path.read_text(), object_pairs_hook=unique)
            for key, entry in entries.items():
                for value in forms(entry):
                    yield from check_text(path, key, value, path.stem != "ja")
        except ValueError as error:
            yield f"{path.name}: {error}"
    tables = []
    for language in ("values", "values-en"):
        path = APP / "res" / language / "widget_strings.xml"
        table = unique((item.attrib["name"], item.text) for item in ElementTree.parse(path).findall("string"))
        for key, value in table.items():
            yield from check_text(path, key, value, language == "values-en")
        tables.append(table)
    if not tables[0] or tables[0].keys() != tables[1].keys():
        yield f"widget resource mismatch: {tables[0].keys() ^ tables[1].keys()}"


PATTERNS = {
    "formatter": re.compile(r"\b(?:SimpleDateFormat|DateTimeFormatter(?:Builder)?|DateFormat|DateUtils|DateIntervalFormat)\b"),
    "assembled date": re.compile(r"\.(?:year|monthValue|dayOfMonth)\}[年月日]"),
    "raw date or clock": re.compile(
        r"\b(?:Text|Note|Caption)\s*\(\s*(?:text\s*=\s*)?(?:\w+\.)?(?:date|startDate|endDate|timeRange|clock)\s*[,)]"
        r"|\$\{\w+\.(?:startDate|endDate|date|timeRange|clock)\}"
    ),
}
# The spreadsheet stores a fixed Japan-time timestamp. The PDF readers match
# printed dates in the original notes, including reconstructed headings.
EXCEPTIONS = {
    ("changes/ChangeDates.kt", "formatter"): 1,
    ("special/PDF239SpecialScheduleParser+Return.kt", "assembled date"): 2,
    ("recovery/RecoveryDocumentCheck.kt", "assembled date"): 9,
    ("recovery/RecoveryClockReader.kt", "assembled date"): 2,
}


def dates():
    remaining = dict(EXCEPTIONS)
    for base in (CORE / "kotlin/jp/n624/takupoke/core", APP / "java/jp/n624/takupoke/android"):
        for path in sorted(base.rglob("*.kt")):
            name = path.relative_to(base).as_posix()
            if path == CORE / "kotlin/jp/n624/takupoke/core/common/JapaneseDateDisplay.kt":
                continue
            for line, source in enumerate(path.read_text().splitlines(), 1):
                if source.lstrip().startswith(("import ", "//", "*", "/*")):
                    continue
                for kind, pattern in PATTERNS.items():
                    for _ in pattern.finditer(source):
                        key = (name, kind)
                        if base.is_relative_to(CORE) and remaining.get(key, 0):
                            remaining[key] -= 1
                        else:
                            yield f"{name}:{line}: {kind} outside shared display formats"
    for key, count in remaining.items():
        if count:
            yield f"unused date exception: {key}"


if __name__ == "__main__":
    problems = [*resources(), *dates()]
    if problems:
        sys.exit("\n".join(problems))
