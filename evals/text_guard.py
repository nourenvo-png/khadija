"""Python twin of app/.../chat/TextGuard.kt: cuts a streaming reply short when it goes wrong.

Same settings file (app/src/main/resources/generation.json), same rules, same shared test cases
(app/src/test/resources/text_guard_cases.json).
"""
from __future__ import annotations

import json
import re
from functools import lru_cache
from pathlib import Path

import regex

ROOT = Path(__file__).resolve().parent.parent
GEN_FILE = ROOT / "app/src/main/resources/generation.json"
_EMOJI = re.compile("[\U0001F000-\U0001FAFF☀-➿⬀-⯿️‍]")


@lru_cache(maxsize=1)
def config() -> dict:
    return json.loads(GEN_FILE.read_text(encoding="utf-8"))


def strip_emoji(s: str) -> str:
    return re.sub(r"[ \t]{2,}", " ", _EMOJI.sub("", s))


class TextGuard:
    def __init__(self):
        c = config()
        g = c["guard"]
        self.stop = c["stop"]
        self.hold = g["hold_chars"]
        self.char_run = regex.compile(r"([^\s\p{N}])\1{%d,}" % (g["char_run"] - 1))
        self.word_rep = regex.compile(r"(?<![\p{L}\p{N}])([\p{L}\p{N}]+)(?:\s+\1(?![\p{L}\p{N}])){%d,}" % (g["word_repeat"] - 1))
        self.phrase_rep = regex.compile(r"((?:[\p{L}\p{N}]+[\s،,.!?؟]+){%d,%d}[\p{L}\p{N}]+)[\s،,.!?؟]+\1(?![\p{L}\p{N}])"
                                        % (g["phrase_min_words"] - 1, g["phrase_max_words"] - 1))
        self.raw = ""
        self.emitted = 0
        self.reason: str | None = None

    @property
    def stopped(self) -> bool:
        return self.reason is not None

    def feed(self, piece: str) -> str:
        if self.stopped:
            return ""
        self.raw += piece
        clean = self._process(self.raw)
        end = len(clean) if self.stopped else max(self.emitted, len(clean) - self.hold)
        return self._take(clean, end)

    def finish(self, truncated: bool = False) -> str:
        clean = self._process(self.raw)
        if truncated and not self.stopped:
            self.reason = "max_tokens"
            ends = [i for i, ch in enumerate(clean) if ch in ".!?؟\n"]
            if ends and ends[-1] >= self.emitted and ends[-1] > 0:
                clean = clean[: ends[-1] + 1]
        clean = clean.rstrip()
        return self._take(clean, len(clean))

    def _take(self, clean: str, end: int) -> str:
        end = min(end, len(clean))
        if end <= self.emitted:
            return ""
        out = clean[self.emitted:end]
        self.emitted = end
        return out

    def _process(self, text: str) -> str:
        t = strip_emoji(text)
        cut = len(t)

        def cut_at(i: int, why: str):
            nonlocal cut
            if i < cut:
                cut = i
                self.reason = why
        for s in self.stop:
            i = t.find(s)
            if i >= 0:
                cut_at(i, "stop")
        m = self.char_run.search(t)
        if m:
            cut_at(m.start(), "char_run")
        m = self.word_rep.search(t)
        if m:
            cut_at(m.start() + len(m.group(1)), "word_repeat")
        m = self.phrase_rep.search(t)
        if m:
            cut_at(m.start() + len(m.group(1)), "phrase_repeat")
        return t[:cut].rstrip() if cut < len(t) else t


def guard_text(text: str, truncated: bool = False, piece: int = 3) -> tuple[str, str | None]:
    """Run a whole reply through the guard in small pieces, like a stream. Returns (text, reason)."""
    g = TextGuard()
    out = "".join(g.feed(text[i:i + piece]) for i in range(0, len(text), piece))
    out += g.finish(truncated)
    return out, g.reason
