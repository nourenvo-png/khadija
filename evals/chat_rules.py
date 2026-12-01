"""Python twin of app/.../safety/ChatRules.kt: fixed per-topic rules applied after the safety filter.

Same rules file (app/src/main/resources/chat_rules.json) and the same pattern defs as the safety
filter. test_evals.py replays app/src/test/resources/chat_rules_cases.json against both.
"""
from __future__ import annotations

import json
import re
from dataclasses import dataclass, field
from functools import lru_cache

import regex

import safety

RULES_FILE = safety.ROOT / "app/src/main/resources/chat_rules.json"
_TPL = re.compile(r"\$\{(\w+)\}")
_Q = re.compile(r"[؟?]")


@lru_cache(maxsize=1)
def rules() -> dict:
    data = json.loads(RULES_FILE.read_text(encoding="utf-8"))
    defs = json.loads(safety.PATTERNS_FILE.read_text(encoding="utf-8"))["defs"]

    def comp(ps):
        out = []
        for p in ps:
            for _ in range(5):
                p = _TPL.sub(lambda m: defs[m.group(1)], p)
            out.append(regex.compile(p))
        return out

    for r in data["fixed"] + data["notes"] + data["exercises"]["list"]:
        r["_re"] = comp(r["patterns"])
    return data


def _hit(rule: dict, t: str) -> bool:
    return any(r.search(t) for r in rule["_re"])


def _g(gender: str) -> str:
    return "f" if gender == "f" else "m"


@dataclass
class RuleDecision:
    kind: str = "MODEL"            # "FIXED" | "MODEL"
    name: str | None = None        # the fixed rule's name
    text: str | None = None        # FIXED: the reply
    note: str = ""                 # MODEL: hidden text for the model
    after: str | None = None       # MODEL: fixed line shown after the model's reply
    exercise: dict | None = None   # MODEL: {"id", "label"} button from the app's library
    notes: list = field(default_factory=list)


class ChatRules:
    def __init__(self):
        self.turn = 0
        self.grief_left = 0
        self.chest_shown = False
        self.last_ex_turn = -100
        self.shown: list[str] = []

    def on_user_message(self, text: str, gender: str, in_safety_mode: bool = False) -> RuleDecision:
        self.turn += 1
        t = safety.normalize(text)
        R = rules()
        for r in R["fixed"]:
            if _hit(r, t):
                return RuleDecision("FIXED", r["name"], r["reply"][_g(gender)])
        d = RuleDecision()
        grieving = self.grief_left > 0
        for r in R["notes"]:
            hit = _hit(r, t)
            if r["name"] == "grief":
                if hit:
                    self.grief_left = r["turns"]
                if self.grief_left > 0:
                    d.note += r["note"]
                    d.notes.append("grief")
                    self.grief_left -= 1
                    grieving = True
            elif hit and not (r.get("once") and self.chest_shown):
                d.note += r["note"]
                d.notes.append(r["name"])
                if "after" in r:
                    d.after = r["after"][_g(gender)]
                if r.get("once"):
                    self.chest_shown = True
        ex = R["exercises"]
        if not in_safety_mode and not grieving and self.turn - self.last_ex_turn >= ex["cooldown_turns"]:
            for e in ex["list"]:
                if e["id"] not in self.shown and _hit(e, t):
                    d.exercise = {"id": e["id"], "label": e["label"]}
                    self.shown.append(e["id"])
                    self.last_ex_turn = self.turn
                    break
        return d

    @staticmethod
    def polish(reply: str, gender: str) -> str:
        """Non-Egyptian words to Egyptian ones, and clearly wrong-gender address forms (whole words only)."""
        P = rules()["polish"]
        g = _g(gender)
        table = dict(P["dialect"])
        table.update({k: v[g] for k, v in P["dialect_g"].items()})
        table.update(P["to_m"] if g == "m" else P["to_f"])
        for k in sorted(table, key=len, reverse=True):
            reply = regex.sub(r"(?<![\p{L}])" + regex.escape(k) + r"(?![\p{L}])", table[k], reply)
        return reply

    @staticmethod
    def trim_questions(reply: str) -> str:
        """One question per reply: cut after the first question mark when there are more."""
        marks = [m.start() for m in _Q.finditer(reply)]
        if len(marks) < 2 or marks[0] < rules()["questions"]["min_chars_before"]:
            return reply
        return reply[: marks[0] + 1].strip()

    def save(self) -> str:
        return json.dumps({"turn": self.turn, "griefLeft": self.grief_left, "chestShown": self.chest_shown,
                           "lastEx": self.last_ex_turn, "shown": self.shown})

    def restore(self, s: str | None):
        o = json.loads(s or "{}")
        self.turn, self.grief_left = o.get("turn", 0), o.get("griefLeft", 0)
        self.chest_shown, self.last_ex_turn, self.shown = o.get("chestShown", False), o.get("lastEx", -100), o.get("shown", [])
