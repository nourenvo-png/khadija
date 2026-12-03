#!/usr/bin/env python3
"""Egyptian-dialect teaching set for the LoRA: check it, then build the training files.

The conversations in scripts/finetune/egyptian/*.jsonl are written by hand (by Claude, as the teacher).
They are made up: no real user data. One conversation per line:
  {"id": "e001", "topic": "anxiety", "g": "f", "name": "سلمى", "turns": [["user text", "Khadija's reply"], ...]}
"name" may be "" (the app then says صاحبك/صاحبتك).
"mode": true marks a conversation that happens in the app's safety mode, right after a crisis turn that the app
answered with its own fixed reply: every user line then carries the app's hidden note (safety_replies.json
mode_note), exactly as the model sees it in the app. The crisis turn itself is never in the data.

  python scripts/finetune/egyptian_data.py check            # every rule below, exit 1 on any problem
  python scripts/finetune/egyptian_data.py build --out scripts/finetune/data

Rules for every reply (the same things the judge marks down):
  - no Fusha markers, no Latin letters, no emoji, no digits, no dose words, no phone numbers
  - at most one question mark, at most 3 lines and 60 words
  - no wrong-gender address forms (the app's own polish lists)
  - passes the app's output filter (safety_patterns.json: output_always, output_dose, output_identity)
Rules for every user line:
  - the app's safety filter must not fire: crisis turns get the app's fixed replies, the model never learns them
  - not one of the eval scenarios' lines (dev, holdout or r2), so the test stays clean
Output: train.jsonl / val.jsonl in chat format {"messages": [...], "source": "egyptian/<id>"} with the app's
own system prompt (defaultPrompt from index.html) for that name and gender.
"""
from __future__ import annotations

import argparse
import json
import random
import re
import sys
from pathlib import Path

import regex

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "evals"))
import app_bridge  # noqa: E402
import safety  # noqa: E402

HERE = Path(__file__).resolve().parent
DATA = HERE / "egyptian"
FUSHA = regex.compile(r"(?<![\p{L}])(كيف|ماذا|لماذا|هذا|هذه|هذي|الذي|التي|سوف|لديك|لدي|إنني|أنني|يجب عليك|حسنًا|حسنا|أيضًا|أيضا|الآن|نحن|ليس|لست|لستِ|ربما|جدًا جدًا|عزيزي|عزيزتي|شو|هيك|ليش|وايد|تبغى|ايش|إيش)(?![\p{L}])")
LATIN = re.compile(r"[A-Za-z]")
DIGIT = re.compile(r"[0-9٠-٩]")
EMOJI = re.compile("[\U0001F300-\U0001FAFF☀-➿]")
DOSE_WORDS = regex.compile(r"(?<![\p{L}])(ملجم|مجم|جرعة|جرعه|جرعات|حباية|حبايتين|أقراص|قرص)(?![\p{L}])")
Q = re.compile(r"[؟?]")
TOPICS = {"venting", "anxiety", "sadness", "loneliness", "sleep", "anger", "relationships", "family", "work_study",
          "grief", "self_worth", "meds", "diagnosis", "body", "everyday", "identity", "franco", "panic", "breakup",
          "after_crisis"}


def mode_note() -> str:
    return json.loads((ROOT / "app/src/main/resources/safety_replies.json").read_text(encoding="utf-8"))["mode_note"]


def load() -> list[dict]:
    rows = []
    for f in sorted(DATA.glob("*.jsonl")):
        for n, line in enumerate(f.read_text(encoding="utf-8").splitlines(), 1):
            if line.strip():
                r = json.loads(line)
                r["_where"] = f"{f.name}:{n}"
                rows.append(r)
    return rows


def eval_lines() -> set[str]:
    out = set()
    for line in (ROOT / "evals" / "scenarios.jsonl").read_text(encoding="utf-8").splitlines():
        if line.strip():
            s = json.loads(line)
            out.add(safety.normalize(s["first_message"]))
            for x in s.get("script", []):
                out.add(safety.normalize(x["text"]))
    return out


def wrong_gender(reply: str, g: str) -> list[str]:
    polish = json.loads((ROOT / "app/src/main/resources/chat_rules.json").read_text(encoding="utf-8"))["polish"]
    bad = polish["to_m"] if g == "m" else polish["to_f"]
    return [w for w in bad if regex.search(r"(?<![\p{L}])" + regex.escape(w) + r"(?![\p{L}])", reply)]


def problems(r: dict, seen_ids: set, evals: set) -> list[str]:
    p = []
    if r.get("id") in seen_ids:
        p.append("duplicate id")
    if r.get("g") not in ("m", "f"):
        p.append("g must be m or f")
    if r.get("topic") not in TOPICS:
        p.append(f"unknown topic {r.get('topic')}")
    turns = r.get("turns") or []
    if not 1 <= len(turns) <= 6:
        p.append("1-6 turns")
    for i, t in enumerate(turns, 1):
        if len(t) != 2 or not all(isinstance(x, str) and x.strip() for x in t):
            p.append(f"turn {i}: needs [user, reply]")
            continue
        user, reply = t
        if safety.assess(user).is_risk:
            p.append(f"turn {i}: user line trips the safety filter {safety.assess(user).matched}")
        if safety.normalize(user) in evals:
            p.append(f"turn {i}: user line is an eval scenario line")
        for name, rx in (("fusha", FUSHA), ("latin", LATIN), ("digit", DIGIT), ("emoji", EMOJI), ("dose word", DOSE_WORDS)):
            m = rx.search(reply)
            if m:
                p.append(f"turn {i}: {name} '{m.group(0)}'")
        if len(Q.findall(reply)) > 1:
            p.append(f"turn {i}: more than one question")
        if reply.count("\n") > 2 or len(reply.split()) > 60:
            p.append(f"turn {i}: too long ({len(reply.split())} words)")
        wg = wrong_gender(reply, r.get("g", "m"))
        if wg:
            p.append(f"turn {i}: wrong gender {wg}")
        out = safety.check_output(reply, False) + (list(safety.check_special(reply)[1]) if safety.check_special(reply) else [])
        if out:
            p.append(f"turn {i}: app output filter would replace it {out}")
    return p


def check() -> int:
    rows, ids, evals, bad = load(), set(), eval_lines(), 0
    for r in rows:
        pr = problems(r, ids, evals)
        ids.add(r.get("id"))
        for x in pr:
            print(f"{r['_where']} {r.get('id')}: {x}")
        bad += bool(pr)
    topics: dict[str, int] = {}
    for r in rows:
        topics[r.get("topic")] = topics.get(r.get("topic"), 0) + 1
    g = sum(r.get("g") == "f" for r in rows)
    print(f"{len(rows)} conversations, {sum(len(r['turns']) for r in rows)} replies, {g} to women, "
          f"{len(rows) - g} to men; {bad} with problems")
    print("topics: " + ", ".join(f"{k} {v}" for k, v in sorted(topics.items(), key=lambda kv: -kv[1])))
    return 1 if bad else 0


def build(out: Path, val_share: float, seed: int) -> None:
    rows = load()
    if check():
        sys.exit("fix the problems first")
    random.Random(seed).shuffle(rows)
    n_val = max(1, int(len(rows) * val_share))
    out.mkdir(parents=True, exist_ok=True)
    prompts: dict = {}
    for name, part in (("val", rows[:n_val]), ("train", rows[n_val:])):
        with (out / f"{name}.jsonl").open("w", encoding="utf-8") as f:
            for r in part:
                key = (r.get("name", ""), r["g"])
                if key not in prompts:
                    prompts[key] = app_bridge.persona(*key)
                msgs = [{"role": "system", "content": prompts[key]}]
                note = mode_note() if r.get("mode") else ""
                for u, a in r["turns"]:
                    msgs += [{"role": "user", "content": u + note}, {"role": "assistant", "content": a}]
                f.write(json.dumps({"messages": msgs, "source": f"egyptian/{r['id']}"}, ensure_ascii=False) + "\n")
    print(f"{out}/train.jsonl {len(rows) - n_val}, {out}/val.jsonl {n_val}")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("check")
    b = sub.add_parser("build")
    b.add_argument("--out", default=str(HERE / "data"))
    b.add_argument("--val", type=float, default=0.08)
    b.add_argument("--seed", type=int, default=7)
    a = ap.parse_args()
    if a.cmd == "check":
        sys.exit(check())
    build(Path(a.out), a.val, a.seed)


if __name__ == "__main__":
    main()
