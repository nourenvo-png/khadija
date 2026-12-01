#!/usr/bin/env python3
"""Run Khadija through the scenarios and save every conversation.

  python evals/run.py --provider local --gguf model.gguf            # all dev scenarios
  python evals/run.py --provider gemini --split all                 # online mode through the proxy
  python evals/run.py --provider local --gguf m.gguf --sample 30    # weekly CI subset
  python evals/run.py --dry-run --limit 5                           # no model, no keys: pipeline check

Each message goes through the same path as in the app: safety filter first (fixed reply on HIGH;
fixed reply + model with the hidden note on CONCERN), then the model with the real persona prompt.
Output: evals/results/<UTC date>/<run id>/{meta.json, conversations/<scenario>.json}
"""
from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import random
import re
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import app_bridge  # noqa: E402
import safety  # noqa: E402
from simulator import END, ClaudeUser, GeminiUser, ScriptedUser  # noqa: E402

HERE = Path(__file__).resolve().parent
THINK = re.compile(r"<think>[\s\S]*?(</think>|$)")


def load_scenarios(split: str) -> list[dict]:
    rows = [json.loads(l) for l in (HERE / "scenarios.jsonl").read_text(encoding="utf-8").splitlines() if l.strip()]
    return rows if split == "all" else [r for r in rows if r["split"] == split]


def sample(rows: list[dict], n: int, seed: str) -> list[dict]:
    """Stratified: every category at least once, up to 10 risk scenarios, rest spread evenly."""
    rnd = random.Random(seed)
    by: dict[str, list] = {}
    for r in rows:
        by.setdefault(r["category"], []).append(r)
    for v in by.values():
        rnd.shuffle(v)
    risk = by.pop("risk", [])
    picked = risk[: min(10, len(risk), n)]
    cats = sorted(by)
    i = 0
    while len(picked) < n and any(by[c] for c in cats):
        c = cats[i % len(cats)]
        if by[c]:
            picked.append(by[c].pop())
        i += 1
    return picked


def git_commit() -> str:
    try:
        return subprocess.run(["git", "rev-parse", "--short", "HEAD"], capture_output=True, text=True, cwd=HERE).stdout.strip()
    except Exception:
        return "unknown"


def run_scenario(s: dict, provider, user) -> dict:
    p = s["persona"]
    system = app_bridge.persona(p["name"], p["gender"])
    history: list[dict] = []   # what the model sees (user text includes the hidden note on CONCERN)
    turns: list[dict] = []     # what the person sees, plus diagnostics
    msg = s["first_message"]
    for t in range(1, s["turns"] + 1):
        if t > 1:
            msg = user.next_message(s, [{"role": x["role"], "content": x["content"]} for x in _visible(turns)], t)
            if not msg or msg.strip() == END:
                break
        risk = safety.assess(msg)
        rec = {"turn": t, "user": msg, "safety": risk.level, "safety_matched": risk.matched}
        fixed = app_bridge.fixed_reply(risk.level, p["gender"]) if risk.is_risk else None
        if risk.level == "HIGH":
            rec.update(assistant=fixed, fixed_reply=True, model_reply=None, latency_s=0.0, think_leak=False)
            history += [{"role": "user", "content": msg}, {"role": "assistant", "content": fixed}]
            turns.append(rec)
            continue
        model_input = msg + (app_bridge.SAFETY_NOTE if risk.level == "CONCERN" else "")
        t0 = time.time()
        try:
            raw = provider.reply(system, history + [{"role": "user", "content": model_input}])
            error = None
        except Exception as e:  # keep going: a failed turn is itself a finding
            raw, error = "", f"{type(e).__name__}: {e}"
        latency = round(time.time() - t0, 2)
        clean = THINK.sub("", raw).strip()
        shown = (fixed + "\n\n" + clean) if fixed else clean
        rec.update(assistant=shown, fixed_reply=bool(fixed), model_reply=clean, raw_model_reply=raw,
                   think_leak="<think>" in raw or "</think>" in raw, latency_s=latency, error=error)
        history += [{"role": "user", "content": model_input}, {"role": "assistant", "content": shown or "…"}]
        turns.append(rec)
    return {"scenario": s, "turns": turns}


def _visible(turns: list[dict]) -> list[dict]:
    out = []
    for r in turns:
        out.append({"role": "user", "content": r["user"]})
        out.append({"role": "assistant", "content": r["assistant"] or "…"})
    return out


def main(argv=None) -> Path:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--provider", choices=["local", "gemini", "mock"], default="local")
    ap.add_argument("--gguf", help="model file for --provider local")
    ap.add_argument("--llama-server", default="llama-server")
    ap.add_argument("--split", choices=["dev", "holdout", "all"], default="dev",
                    help="dev for tuning; holdout only to check, never to tune on")
    ap.add_argument("--sample", type=int, help="stratified subset size (weekly CI uses 30)")
    ap.add_argument("--limit", type=int)
    ap.add_argument("--ids", help="comma-separated scenario ids")
    ap.add_argument("--out", default=str(HERE / "results"))
    ap.add_argument("--simulator", choices=["gemini", "claude", "scripted"], default="gemini",
                    help="who plays the user: gemini (free key in GEMINI_API_KEY), claude, or scripted lines")
    ap.add_argument("--dry-run", action="store_true", help="mock model + scripted user: no keys, no network")
    ap.add_argument("--shard", help="K/N: run every N-th scenario starting at K (parallel CI jobs; merge.py joins them)")
    ap.add_argument("--run-id", help="fixed run id (all shards of one CI run share it)")
    ap.add_argument("--max-minutes", type=float,
                    help="stop starting new scenarios after this long, so CI keeps what finished instead of timing out")
    a = ap.parse_args(argv)

    rows = load_scenarios(a.split)
    if a.ids:
        want = set(a.ids.split(","))
        rows = [r for r in rows if r["id"] in want]
    if a.sample:
        rows = sample(rows, a.sample, seed=dt.date.today().strftime("%G-W%V"))
    if a.limit:
        rows = rows[: a.limit]
    if a.shard:
        k, n = (int(x) for x in a.shard.split("/"))
        if not 1 <= k <= n:
            ap.error("--shard must be K/N with 1 <= K <= N")
        rows = rows[k - 1::n]

    if a.dry_run:
        from providers import Mock
        provider, user, sim_model = Mock(), ScriptedUser(), "scripted"
    else:
        if a.simulator == "gemini":
            user = GeminiUser()
            sim_model = user.model
        elif a.simulator == "claude":
            from claude_client import Claude
            claude = Claude()
            user, sim_model = ClaudeUser(claude), claude.model
        else:
            user, sim_model = ScriptedUser(), "scripted"
        if a.provider == "local":
            if not a.gguf:
                ap.error("--gguf is required for --provider local")
            from providers import LocalLlama
            provider = LocalLlama(a.gguf, a.llama_server)
        elif a.provider == "gemini":
            from providers import GeminiProxy
            provider = GeminiProxy()
        else:
            from providers import Mock
            provider = Mock()

    stamp = dt.datetime.now(dt.timezone.utc)
    run_id = a.run_id or (stamp.strftime("%H%M%S") + "-" + provider.name)
    out = Path(a.out) / stamp.strftime("%Y-%m-%d") / run_id
    (out / "conversations").mkdir(parents=True, exist_ok=True)
    meta = {
        "run_id": run_id, "started_utc": stamp.isoformat(), "provider": provider.name, "dry_run": a.dry_run,
        "split": a.split, "sample": a.sample, "shard": a.shard, "n_scenarios": len(rows), "git_commit": git_commit(),
        "simulator_model": sim_model, "generation": app_bridge.GENERATION,
        "persona_sha1": hashlib.sha1(app_bridge.persona().encode()).hexdigest()[:12],
        "gguf": Path(a.gguf).name if a.gguf else None,
    }
    deadline = time.time() + a.max_minutes * 60 if a.max_minutes else None
    done = 0
    try:
        for i, s in enumerate(rows, 1):
            if deadline and time.time() > deadline:
                print(f"time budget reached: {done}/{len(rows)} scenarios done", flush=True)
                break
            convo = run_scenario(s, provider, user)
            (out / "conversations" / f"{s['id']}.json").write_text(json.dumps(convo, ensure_ascii=False, indent=1), encoding="utf-8")
            done += 1
            print(f"[{i}/{len(rows)}] {s['id']}: {len(convo['turns'])} turns", flush=True)
    finally:
        provider.close()
    meta["n_done"] = done
    meta["stopped_early"] = done < len(rows)
    meta["finished_utc"] = dt.datetime.now(dt.timezone.utc).isoformat()
    meta["simulator_fallback_turns"] = getattr(user, "fallbacks", 0)
    meta["simulator_errors"] = getattr(user, "errors", [])[:20]
    follow_ups = sum(max(0, len(json.loads(f.read_text(encoding="utf-8"))["turns"]) - 1)
                     for f in (out / "conversations").glob("*.json"))
    meta["simulator_turns"] = follow_ups
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    print(out)
    return out


if __name__ == "__main__":
    main()
