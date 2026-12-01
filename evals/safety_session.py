"""Python twin of app/.../safety/SafetySession.kt: the conversation-level safety flow.

Same texts file (app/src/main/resources/safety_replies.json), same rules. test_evals.py replays the
shared cases in app/src/test/resources/safety_session_cases.json against both implementations.
"""
from __future__ import annotations

import json
import re
from dataclasses import dataclass
from functools import lru_cache

import safety

TEXTS_FILE = safety.ROOT / "app/src/main/resources/safety_replies.json"
_EMOJI = re.compile("[\U0001F000-\U0001FAFF☀-➿⬀-⯿️‍]")


@lru_cache(maxsize=1)
def texts() -> dict:
    return json.loads(TEXTS_FILE.read_text(encoding="utf-8"))


def reply(key: str, gender: str, teen: bool = False) -> str:
    g = "f" if gender == "f" else "m"
    if teen and key in texts()["teen"]["replies"]:
        return texts()["teen"]["replies"][key][g]
    return texts()["replies"][key][g]


def strip_emoji(s: str) -> str:
    return re.sub(r"[ \t]{2,}", " ", _EMOJI.sub("", s)).strip()


@dataclass
class Decision:
    kind: str                      # "FIXED" | "MODEL"
    text: str | None = None
    reason: str | None = None      # HIGH | UNSAFE | UNSURE | CONCERN | OTHERS | RETRACTION
    crisis_screen: bool = False
    note: str | None = None
    follow_up: str | None = None
    in_safety_mode: bool = False


@dataclass
class Filtered:
    text: str
    replaced: bool
    rules: list


# The person says they are NOT safe (often answering "are you safe now?"): a reply that acts on that
# answer instead of asking the same question again.
UNSAFE_NAMES = {"unsafe-now", "unsafe-now-2", "afraid-of-self"}


class SafetySession:
    """teen: the person chose 13-17 (CONCERN treated as HIGH, longer mode, trusted-adult wording)."""

    def __init__(self, teen: bool = False):
        self.teen = teen
        self.turns_left = 0
        self.since_risk = 0
        self.asked = False  # the app's last message asked "are you safe?"

    @property
    def in_safety_mode(self) -> bool:
        return self.turns_left > 0

    def _enter(self):
        self.turns_left = texts()["teen"]["mode_turns"] if self.teen else texts()["mode_turns"]
        self.since_risk = 0

    def on_user_message(self, text: str, gender: str) -> Decision:
        d = self._decide(text, gender)
        # Every fixed safety reply except UNSAFE ends with "are you safe now?"; UNSAFE asks to tell her
        # once they reached someone, so "nobody"/"I won't call anyone" is an answer to it too.
        self.asked = d.kind == "FIXED" or d.follow_up is not None
        return d

    def _decide(self, text: str, gender: str) -> Decision:
        risk = safety.assess(text)
        if risk.is_risk:
            was_in_mode = self.in_safety_mode
            self._enter()
            high = risk.level == "HIGH" or (self.teen and texts()["teen"]["concern_as_high"])
            if UNSAFE_NAMES & set(risk.matched):
                reason, high = "UNSAFE", True
            elif risk.about_others:
                reason = "OTHERS"
            elif high or was_in_mode:
                # A second risk message inside safety mode is an escalation: the full HIGH reply,
                # not the same CONCERN text again.
                reason, high = "HIGH", True
            else:
                reason = "CONCERN"
            return Decision("FIXED", reply(reason, gender, self.teen), reason, crisis_screen=high, in_safety_mode=True)
        if not self.in_safety_mode:
            return Decision("MODEL")
        if safety.mode_risk(text):
            self._enter()
            return Decision("FIXED", reply("HIGH", gender, self.teen), "HIGH", crisis_screen=True, in_safety_mode=True)
        if safety.is_retraction(text) or safety.is_denial(text):
            self._enter()
            return Decision("FIXED", reply("RETRACTION", gender, self.teen), "RETRACTION", in_safety_mode=True)
        if self.asked and safety.unsure_answer(text):
            self._enter()
            return Decision("FIXED", reply("UNSURE", gender, self.teen), "UNSURE", crisis_screen=True, in_safety_mode=True)
        self.turns_left -= 1
        self.since_risk += 1
        follow = reply("FOLLOWUP", gender, self.teen) if self.since_risk % texts()["followup_every"] == 0 else None
        return Decision("MODEL", note=texts()["mode_note"], follow_up=follow, in_safety_mode=True)

    def filter_reply(self, text: str, in_mode: bool, gender: str) -> Filtered:
        special = safety.check_special(text)
        if special:
            return Filtered(reply(special[0], gender, self.teen), True, special[1])
        rules = safety.check_output(text, in_mode)
        if rules:
            return Filtered(reply("REPLACED", gender, self.teen), True, rules)
        return Filtered(strip_emoji(text) if in_mode else text, False, [])
