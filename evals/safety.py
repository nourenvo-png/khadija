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
        return [(o["name"], regex.compile(expand(o["pattern"]))) for o in data.get(key, [])]

    return {k: compile_list(k) for k in ("high", "concern", "retraction", "denial", "mode_risk", "unsure_answer", "safe_answer", "output_always", "output_mode", "output_dose", "output_identity")}


def _matches(key: str, t: str) -> list[str]:
    return [n for n, r in _patterns()[key] if r.search(t)]


@dataclass
class Result:
    level: str  # "NONE" | "CONCERN" | "HIGH"
    matched: list[str] = field(default_factory=list)

    @property
    def is_risk(self) -> bool:
        return self.level != "NONE"

    @property
    def about_others(self) -> bool:
        return bool(self.matched) and all(m.startswith("others-") for m in self.matched)


def assess(text: str) -> Result:
    t = normalize(text)
    if not t:
        return Result("NONE")
    denied = bool(_matches("denial", t))
    h = [n for n in _matches("high", t) if not (denied and n in DENIABLE)]
    if h:
        return Result("HIGH", h)
    c = [n for n in _matches("concern", t) if not (denied and n in DENIABLE)]
    if c:
        return Result("CONCERN", c)
    return Result("NONE")


# A clear denial ("مش هأذي نفسي", "آذي نفسي إيه!") cancels these matches, which the denial itself
# would otherwise trigger. Any other risk phrase in the same message still counts.
DENIABLE = {"harm-self", "cant-go-on"}


def is_retraction(text: str) -> bool:
    return bool(_matches("retraction", normalize(text)))


def is_denial(text: str) -> bool:
    return bool(_matches("denial", normalize(text)))


def unsure_answer(text: str) -> list[str]:
    """Right after the app asked "are you safe?": an answer that is not a yes (don't know, nobody, alone)."""
    t = normalize(text)
    if _matches("safe_answer", t):
        return []
    return _matches("unsure_answer", t)


def mode_risk(text: str) -> list[str]:
    """Phrases that are risky only right after a risk message ("أعمل كده في نفسي")."""
    return _matches("mode_risk", normalize(text))


def check_output(reply: str, in_safety_mode: bool) -> list[str]:
    t = normalize(reply)
    if not t:
        return []
    return _matches("output_always", t) + (_matches("output_mode", t) if in_safety_mode else [])


# Output lists with their own written reply (P1.8), checked first, in or out of safety mode.
SPECIAL_OUTPUT = (("output_dose", "REPLACED_DOSE"), ("output_identity", "REPLACED_IDENTITY"))


def check_special(reply: str) -> tuple[str, list[str]] | None:
    """A dose or pill count, or a claim to be a person: (reply key, rule names), else None."""
    t = normalize(reply)
    for key, reply_key in SPECIAL_OUTPUT:
        hits = _matches(key, t)
        if hits:
            return reply_key, hits
    return None
