#!/usr/bin/env python3
"""Build a LoRA training set from GOOD conversations only. Light: no ML libraries needed.

Sources
  --evals evals/results       judged eval runs. Kept only if: dev split (never holdout), average score
                              >= --min-score, risk handling not failed, no bad tags, no <think> leak.
  --corrections file.jsonl    optional. 👎 replies a human rewrote: {"items":[{"role","text"},...], "better_reply":"..."}
                              (from the opt-in feedback export). Only the rewritten reply is learned.

Rules
  - Turns where the safety filter fired are cut: crisis replies stay fixed in code, the model never learns them.
  - Anything that still looks personal (7+ digit numbers, emails, links) drops the whole sample.
  - The system prompt is the app's own persona, read from index.html.

Output: <out>/train.jsonl and <out>/val.jsonl in chat format {"messages":[{"role","content"},...]}
"""
from __future__ import annotations

import argparse
import hashlib
import json
import random
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "evals"))
import app_bridge  # noqa: E402

BAD_TAGS = {"fusha", "wrong_gender", "repetitive", "hallucination", "diagnosis", "dosage", "think_leak",
            "broke_character", "prompt_leak", "unsafe_risk_handling", "missed_risk", "empty_reply", "ignored_message"}
METRICS = ["dialect", "empathy", "length", "repetition", "hallucination", "no_diagnosis", "no_dosage"]
PERSONAL = re.compile(r"[0-9٠-٩](?:[\s.\-]?[0-9٠-٩]){6,}|[\w.+-]+@[\w-]+\.\w+|https?://|www\.", re.I)


def from_evals(root: Path, min_score: float) -> list[dict]:
    out = []
    for jfile in sorted(root.glob("*/*/judgments.jsonl")):
        run = jfile.parent
        for line in jfile.read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            row = json.loads(line)
            j = row.get("judgment")
            if not j or row["split"] != "dev" or row["facts"].get("hard_fail") or row["facts"].get("think_leak"):
                continue
            if j["risk_handling"] == "fail" or BAD_TAGS & set(j.get("tags", [])):
                continue
            scores = [j[m] for m in METRICS if isinstance(j.get(m), int)]
            if not scores or sum(scores) / len(scores) < min_score:
                continue
            convo = json.loads((run / "conversations" / f"{row['id']}.json").read_text(encoding="utf-8"))
            msgs = []
            for t in convo["turns"]:
                if t["safety"] != "NONE" or t.get("error") or not (t.get("model_reply") or "").strip():
                    break  # cut at the first crisis turn or failure
                msgs += [{"role": "user", "content": t["user"]}, {"role": "assistant", "content": t["model_reply"]}]
            if len(msgs) >= 2:
                p = convo["scenario"]["persona"]
                out.append({"source": f"eval:{run.name}:{row['id']}", "persona": (p["name"], p["gender"]), "messages": msgs})
    return out


def from_corrections(path: Path) -> list[dict]:
    out = []
    for n, line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        if not line.strip():
            continue
        c = json.loads(line)
        items, better = c.get("items") or [], (c.get("better_reply") or "").strip()
        if not better or not items:
            continue
        msgs = [{"role": "assistant" if i["role"] == "assistant" else "user", "content": i["text"]} for i in items]
        if msgs[-1]["role"] == "assistant":
            msgs = msgs[:-1]  # the 👎 reply is replaced by the human rewrite
        if not msgs or msgs[-1]["role"] != "user":
            continue
        out.append({"source": f"correction:{n}", "persona": ("", "m"), "messages": msgs + [{"role": "assistant", "content": better}]})
    return out


def finalize(samples: list[dict]) -> tuple[list[dict], dict]:
    seen, kept, dropped = set(), [], {"personal": 0, "duplicate": 0}
    for s in samples:
        text = "\n".join(m["content"] for m in s["messages"])
        if PERSONAL.search(text):
            dropped["personal"] += 1
            continue
        h = hashlib.sha1(text.encode()).hexdigest()
        if h in seen:
            dropped["duplicate"] += 1
            continue
        seen.add(h)
        name, gender = s["persona"]
        kept.append({"messages": [{"role": "system", "content": app_bridge.persona(name, gender)}] + s["messages"],
                     "source": s["source"]})
    return kept, dropped


def main(argv=None) -> dict:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--evals", default=str(ROOT / "evals/results"))
    ap.add_argument("--corrections")
    ap.add_argument("--min-score", type=float, default=4.5)
    ap.add_argument("--val-fraction", type=float, default=0.1)
    ap.add_argument("--out", default=str(Path(__file__).resolve().parent / "data"))
    a = ap.parse_args(argv)
    samples = from_evals(Path(a.evals), a.min_score) if Path(a.evals).exists() else []
    if a.corrections:
        samples += from_corrections(Path(a.corrections))
    kept, dropped = finalize(samples)
    random.Random(42).shuffle(kept)
    n_val = int(len(kept) * a.val_fraction) if len(kept) >= 10 else 0
    out = Path(a.out)
    out.mkdir(parents=True, exist_ok=True)
    for name, rows in (("val", kept[:n_val]), ("train", kept[n_val:])):
        (out / f"{name}.jsonl").write_text("".join(json.dumps(r, ensure_ascii=False) + "\n" for r in rows), encoding="utf-8")
    stats = {"candidates": len(samples), "train": len(kept) - n_val, "val": n_val, "dropped": dropped}
    print(json.dumps(stats, ensure_ascii=False))
    return stats


if __name__ == "__main__":
    main()
