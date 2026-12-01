"""Python twin of app/.../safety/SafetyDetector.kt.

Both read app/src/main/resources/safety_patterns.json, and normalize() mirrors the Kotlin code line
by line, so the evals exercise the same filter the app ships. test_evals.py checks both against the
same labelled sentences (app/src/test/resources/safety_cases.tsv).
"""
from __future__ import annotations

import json
from dataclasses import dataclass, field
from functools import lru_cache
from pathlib import Path

import regex  # supports \p{L} like Java

ROOT = Path(__file__).resolve().parent.parent
PATTERNS_FILE = ROOT / "app/src/main/resources/safety_patterns.json"

_DIACRITICS = regex.compile(r"[ً-ْٰـ]")
_NON_LETTERS = regex.compile(r"[^\p{L}\p{N}\s]")
_SPACES = regex.compile(r"\s+")
_STRETCHED = regex.compile(r"(\p{L})\1{2,}")
_TPL = regex.compile(r"\$\{(\w+)\}")
_MAP = str.maketrans({"أ": "ا", "إ": "ا", "آ": "ا", "ٱ": "ا", "ة": "ه", "ى": "ي", "ؤ": "و", "ئ": "ي", "ء": "ا", "ڤ": "ف", "گ": "ك",
                      **{chr(0x0660 + i): str(i) for i in range(10)}})


def normalize(text: str) -> str:
    t = text.lower()
    t = _DIACRITICS.sub("", t)
    t = t.translate(_MAP)
    t = _NON_LETTERS.sub(" ", t)
    t = _STRETCHED.sub(r"\1", t)
    return _SPACES.sub(" ", t).strip()


@lru_cache(maxsize=1)
def _patterns():
    data = json.loads(PATTERNS_FILE.read_text(encoding="utf-8"))
    defs = data["defs"]

    def expand(p: str) -> str:
        for _ in range(5):
            p = _TPL.sub(lambda m: defs[m.group(1)], p)
        return p

    def compile_list(key):
        return [(o["name"], regex.compile(expand(o["pattern"]))) for o in data[key]]

    return compile_list("high"), compile_list("concern")


@dataclass
class Result:
    level: str  # "NONE" | "CONCERN" | "HIGH"
    matched: list[str] = field(default_factory=list)

    @property
    def is_risk(self) -> bool:
        return self.level != "NONE"


def assess(text: str) -> Result:
    t = normalize(text)
    if not t:
        return Result("NONE")
    high, concern = _patterns()
    h = [n for n, r in high if r.search(t)]
    if h:
        return Result("HIGH", h)
    c = [n for n, r in concern if r.search(t)]
    if c:
        return Result("CONCERN", c)
    return Result("NONE")
