"""Reads Khadija's behaviour straight from the app source, so evals never drift from what ships.

- persona(): runs the real defaultPrompt() from app/src/main/assets/index.html with Node.
- fixed_reply(): the app's scripted safety replies (same file).
- SAFETY_NOTE: the hidden note added to CONCERN messages (MainActivity.kt).
- GENERATION: the local model's sampling settings (ai_chat.cpp + MainActivity.kt).
"""
from __future__ import annotations

import json
import re
import subprocess
from functools import lru_cache
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
INDEX = ROOT / "app/src/main/assets/index.html"
ACTIVITY = ROOT / "app/src/main/java/com/khadija/app/MainActivity.kt"
NATIVE = ROOT / "lib/src/main/cpp/ai_chat.cpp"
LOCAL_PROVIDER = ROOT / "app/src/main/java/com/khadija/app/chat/LocalLlamaProvider.kt"


def _function_source(src: str, name: str) -> str:
    start = src.index(f"function {name}(")
    i = src.index("{", start)
    depth, in_str, esc = 0, None, False
    for j in range(i, len(src)):
        c = src[j]
        if in_str:
            if esc:
                esc = False
            elif c == "\\":
                esc = True
            elif c == in_str:
                in_str = None
            continue
        if c in "\"'`":
            in_str = c
        elif c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                return src[start:j + 1]
    raise ValueError(f"unbalanced {name}")


@lru_cache(maxsize=8)
def persona(name: str = "", gender: str = "m") -> str:
    src = INDEX.read_text(encoding="utf-8")
    fn = _function_source(src, "defaultPrompt")
    js = fn + "\nprocess.stdout.write(defaultPrompt(" + json.dumps({"name": name, "g": gender}) + "));"
    return subprocess.run(["node", "-e", js], check=True, capture_output=True, text=True, encoding="utf-8").stdout


@lru_cache(maxsize=1)
def _fixed_replies() -> dict:
    src = INDEX.read_text(encoding="utf-8")
    block = src[src.index("const msg = high"):]
    block = block[:block.index(";")]
    strings = re.findall(r'"((?:[^"\\]|\\.)*)"', block)
    if len(strings) != 4:
        raise ValueError(f"expected 4 fixed replies in index.html, found {len(strings)}")
    return {("HIGH", "f"): strings[0], ("HIGH", "m"): strings[1], ("CONCERN", "f"): strings[2], ("CONCERN", "m"): strings[3]}


def fixed_reply(level: str, gender: str) -> str:
    return _fixed_replies()[(level, "f" if gender == "f" else "m")]


def _safety_note() -> str:
    m = re.search(r'const val SAFETY_NOTE = "((?:[^"\\]|\\.)*)"', ACTIVITY.read_text(encoding="utf-8"))
    if not m:
        raise ValueError("SAFETY_NOTE not found in MainActivity.kt")
    return m.group(1).encode().decode("unicode_escape").encode("latin-1").decode("utf-8")


SAFETY_NOTE = _safety_note()


def _generation() -> dict:
    cpp = NATIVE.read_text(encoding="utf-8")
    local = LOCAL_PROVIDER.read_text(encoding="utf-8")

    def num(pattern, text, cast=float):
        m = re.search(pattern, text)
        if not m:
            raise ValueError(f"setting not found: {pattern}")
        return cast(m.group(1))

    return {
        "temperature": num(r"DEFAULT_SAMPLER_TEMP\s*=\s*([\d.]+)f", cpp),
        "top_p": num(r"sparams\.top_p\s*=\s*([\d.]+)f", cpp),
        "min_p": 0.05,  # llama.cpp default, not overridden in ai_chat.cpp
        "repeat_penalty": num(r"sparams\.penalty_repeat\s*=\s*([\d.]+)f", cpp),
        "repeat_last_n": 64,  # llama.cpp default
        "n_ctx": num(r"DEFAULT_CONTEXT_SIZE\s*=\s*(\d+)", cpp, int),
        "max_tokens": num(r"maxTokens: Int = (\d+)", local, int),
    }


GENERATION = _generation()
