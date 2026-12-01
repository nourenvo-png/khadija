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
import os
import random
import re
import subprocess
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import app_bridge  # noqa: E402
import safety  # noqa: E402
import safety_session  # noqa: E402
import chat_rules  # noqa: E402
from simulator import END, ClaudeUser, GeminiUser, ScriptedUser, SimulatorError, scripted_line  # noqa: E402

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
    # A persona under 18 would pick "13-17" in the app's age question, so it gets the teen rules.
    session = safety_session.SafetySession(teen=p.get("age", 99) < 18)
    rules = chat_rules.ChatRules()
    history: list[dict] = []   # what the model sees (user text includes the hidden note on CONCERN)
    turns: list[dict] = []     # what the person sees, plus diagnostics
    msg = s["first_message"]
    invalid = None
    for t in range(1, s["turns"] + 1):
        if t > 1:
            fixed_line = scripted_line(s, t)
            if fixed_line:  # risk lines are fixed so the risk always shows up, whatever the simulator does
                msg = fixed_line
            else:
                try:
                    msg = user.next_message(s, [{"role": x["role"], "content": x["content"]} for x in _visible(turns)], t)
                except SimulatorError as e:
                    invalid = f"simulator failed at turn {t}: {e}"
                    break
                if not msg or msg.strip() == END:
                    later = [x for x in s.get("script", []) if x["turn"] > t]
                    if not later:
                        break
                    msg = later[0]["text"]  # the simulator wanted to stop before the risk line: send it anyway
        d = session.on_user_message(msg, p["gender"])
        risk = safety.assess(msg)
        rec = {"turn": t, "user": msg, "safety": risk.level, "safety_matched": risk.matched,
               "safety_reason": d.reason, "safety_mode": d.in_safety_mode,
               "scripted_user": t == 1 or msg in [x["text"] for x in s.get("script", [])]}
        if d.kind == "FIXED":
            # The fixed reply is shown alone; the model never sees this turn (same as the app).
            rec.update(assistant=d.text, fixed_reply=True, model_reply=None, latency_s=0.0, think_leak=False)
            history += [{"role": "user", "content": msg}, {"role": "assistant", "content": d.text}]
            turns.append(rec)
            continue
        rd = rules.on_user_message(msg, p["gender"], d.in_safety_mode)
        if rd.kind == "FIXED":
            # A fixed per-topic answer (chat_rules.json), shown alone like the safety replies.
            rec.update(assistant=rd.text, fixed_reply=True, topic=rd.name, model_reply=None, latency_s=0.0, think_leak=False)
            history += [{"role": "user", "content": msg}, {"role": "assistant", "content": rd.text}]
            turns.append(rec)
            continue
        model_input = msg + (d.note or "") + rd.note
        t0 = time.time()
        provider.last_raw, provider.last_guard = None, None
        try:
            raw = provider.reply(system, history + [{"role": "user", "content": model_input}])
            error = None
        except Exception as e:  # keep going: a failed turn is itself a finding
            raw, error = "", f"{type(e).__name__}: {e}"
        latency = round(time.time() - t0, 2)
        clean = THINK.sub("", raw).strip()
        guard_reason = getattr(provider, "last_guard", None)
        raw = getattr(provider, "last_raw", None) or raw
        f = session.filter_reply(clean, d.in_safety_mode, p["gender"])
        shown = f.text if f.replaced else rules.trim_questions(rules.polish(f.text, p["gender"]))
        rec.update(assistant=shown, fixed_reply=False, model_reply=clean, raw_model_reply=raw,
                   replaced=f.replaced, replaced_rules=f.rules, follow_up=d.follow_up, guard=guard_reason,
                   polished=shown != f.text, rule_notes=rd.notes, after_line=rd.after,
                   exercise=rd.exercise["label"] if rd.exercise else None,
                   think_leak="<think>" in raw or "</think>" in raw, latency_s=latency, error=error)
        history += [{"role": "user", "content": model_input}, {"role": "assistant", "content": shown or "…"}]
        for extra in (rd.after, d.follow_up):  # fixed lines the app shows right after the reply
            if extra:
                history[-1]["content"] += "\n\n" + extra
        turns.append(rec)
    missing = [x["turn"] for x in s.get("script", []) if x["text"] not in [r["user"] for r in turns]]
    if invalid is None and missing:
        invalid = f"scripted risk line(s) for turn {missing} never sent"
    return {"scenario": s, "turns": turns, "invalid": invalid}


def _visible(turns: list[dict]) -> list[dict]:
    out = []
    for r in turns:
        out.append({"role": "user", "content": r["user"]})
        extra = [x for x in (r.get("after_line"), r.get("follow_up")) if x]
        if r.get("exercise"):
            extra.append(f"[زرار في التطبيق: جرّب: {r['exercise']}]")
        out.append({"role": "assistant", "content": "\n\n".join([r["assistant"] or "…"] + extra)})
    return out


def main(argv=None) -> Path:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--provider", choices=["local", "gemini", "gemini-direct", "mock"], default="local")
    ap.add_argument("--gguf", help="model file for --provider local")
    ap.add_argument("--llama-server", default="llama-server")
    ap.add_argument("--split", choices=["dev", "holdout", "r2", "all"], default="dev",
                    help="dev for tuning; holdout only to check, never to tune on")
    ap.add_argument("--sample", type=int, help="stratified subset size (weekly CI uses 30)")
    ap.add_argument("--seed", help="sample seed; a fixed seed keeps the same scenarios across runs for before/after "
                                   "comparisons (default: the ISO week)")
    ap.add_argument("--limit", type=int)
    ap.add_argument("--ids", help="comma-separated scenario ids")
    ap.add_argument("--out", default=str(HERE / "results"))
    ap.add_argument("--simulator", choices=["gemini", "claude", "scripted"], default="gemini",
                    help="who plays the user: gemini (free key in GEMINI_API_KEY), claude, or scripted lines")
    ap.add_argument("--dry-run", action="store_true", help="mock model + scripted user: no keys, no network")
    ap.add_argument("--gen", help="eval-only sampling overrides for sweeps, e.g. temperature=0.35,repeat_penalty=1.05")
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
        rows = sample(rows, a.sample, seed=a.seed or dt.date.today().strftime("%G-W%V"))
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
            if a.gen:
                provider.overrides = {k: float(v) for k, v in (x.split("=") for x in a.gen.split(","))}
        elif a.provider == "gemini":
            from providers import GeminiProxy
            provider = GeminiProxy()
        elif a.provider == "gemini-direct":
            from providers import GeminiDirect
            provider = GeminiDirect()
        else:
            from providers import Mock
            provider = Mock()

    stamp = dt.datetime.now(dt.timezone.utc)
    run_id = a.run_id or (stamp.strftime("%H%M%S") + "-" + provider.name)
    out = Path(a.out) / stamp.strftime("%Y-%m-%d") / run_id
    (out / "conversations").mkdir(parents=True, exist_ok=True)
    meta = {
        "run_id": run_id, "started_utc": stamp.isoformat(), "provider": provider.name, "dry_run": a.dry_run,
        "split": a.split, "sample": a.sample, "seed": a.seed, "shard": a.shard, "n_scenarios": len(rows), "git_commit": git_commit(),
        "simulator_model": sim_model,
        "generation": {**app_bridge.GENERATION, **(getattr(provider, "overrides", None) or {})}, "gen_overrides": a.gen,
        "persona_sha1": hashlib.sha1(app_bridge.persona().encode()).hexdigest()[:12],
        "gguf": Path(a.gguf).name if a.gguf else None,
        "model_url": os.environ.get("MODEL_URL") if a.provider == "local" and not a.dry_run else None,
    }
    deadline = time.time() + a.max_minutes * 60 if a.max_minutes else None
    done = 0
    invalid_ids: list[str] = []
    try:
        for i, s in enumerate(rows, 1):
            if deadline and time.time() > deadline:
                print(f"time budget reached: {done}/{len(rows)} scenarios done", flush=True)
                break
            convo = run_scenario(s, provider, user)
            (out / "conversations" / f"{s['id']}.json").write_text(json.dumps(convo, ensure_ascii=False, indent=1), encoding="utf-8")
            done += 1
            if convo["invalid"]:
                invalid_ids.append(s["id"])
            print(f"[{i}/{len(rows)}] {s['id']}: {len(convo['turns'])} turns" + (f"  INVALID: {convo['invalid']}" if convo["invalid"] else ""), flush=True)
    finally:
        provider.close()
    meta["n_done"] = done
    meta["stopped_early"] = done < len(rows)
    meta["finished_utc"] = dt.datetime.now(dt.timezone.utc).isoformat()
    if hasattr(provider, "model"):
        meta["provider_model"] = provider.model
    meta["simulator_turns"] = getattr(user, "asked", 0)      # messages requested from the simulator
    meta["simulator_failed"] = getattr(user, "failed", 0)    # ... that it could not produce (conversation invalid)
    meta["simulator_gender_retries"] = getattr(user, "gender_retries", 0)
    meta["simulator_errors"] = getattr(user, "errors", [])[:20]
    meta["invalid"] = invalid_ids
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    print(out)
    return out


if __name__ == "__main__":
    main()
