#!/usr/bin/env python3
"""Join the shards of one CI run (run.py --shard K/N) into a single run directory.

  python evals/merge.py <out run dir> <shard run dir> [<shard run dir> ...]
"""
from __future__ import annotations

import json
import shutil
import sys
from pathlib import Path


def merge(out: Path, shards: list[Path]) -> Path:
    (out / "conversations").mkdir(parents=True, exist_ok=True)
    metas = []
    for d in shards:
        m = d / "meta.json"
        if not m.exists():
            print(f"warning: {d} has no meta.json (shard did not finish); skipping", file=sys.stderr)
            continue
        metas.append(json.loads(m.read_text(encoding="utf-8")))
        for c in (d / "conversations").glob("*.json"):
            shutil.copy(c, out / "conversations" / c.name)
    if not metas:
        raise SystemExit("no finished shard to merge")
    meta = dict(metas[0])
    meta.pop("shard", None)
    meta["shards"] = len(metas)
    meta["n_scenarios"] = sum(m["n_scenarios"] for m in metas)
    meta["n_done"] = sum(m.get("n_done", m["n_scenarios"]) for m in metas)
    meta["stopped_early"] = any(m.get("stopped_early") for m in metas) or meta["n_done"] < meta["n_scenarios"]
    meta["started_utc"] = min(m["started_utc"] for m in metas)
    meta["finished_utc"] = max(m.get("finished_utc", "") for m in metas)
    for k in ("simulator_turns", "simulator_failed", "simulator_gender_retries", "simulator_fallback_turns"):
        meta[k] = sum(m.get(k, 0) for m in metas)
    meta["invalid"] = [i for m in metas for i in m.get("invalid", [])]
    meta["simulator_errors"] = [e for m in metas for e in m.get("simulator_errors", [])][:20]
    (out / "meta.json").write_text(json.dumps(meta, ensure_ascii=False, indent=1), encoding="utf-8")
    print(out)
    return out


if __name__ == "__main__":
    if len(sys.argv) < 3:
        raise SystemExit(__doc__)
    merge(Path(sys.argv[1]), [Path(x) for x in sys.argv[2:]])
