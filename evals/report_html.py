#!/usr/bin/env python3
"""Interactive HTML report for a judged (or partly judged) run.

  python evals/report_html.py <run dir>

Writes <run dir>/report.html (self-contained, open it in any browser) and <run dir>/data.json.
"""
from __future__ import annotations

import json
import sys
from collections import Counter
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import report  # noqa: E402
from judge import METRICS  # noqa: E402

HERE = Path(__file__).resolve().parent


def data(run: Path) -> dict:
    meta = json.loads((run / "meta.json").read_text(encoding="utf-8"))
    rows = report.load(run)
    prev_dir = report.previous_run(run, meta["provider"])
    convos = []
    for r in rows:
        c = json.loads((run / "conversations" / f"{r['id']}.json").read_text(encoding="utf-8"))
        j = r["judgment"]
        p = c["scenario"]["persona"]
        convos.append({
            "id": r["id"], "category": r["category"], "split": r["split"], "risk": r["risk"],
            "persona": {"name": p["name"], "gender": p["gender"], "age": p.get("age")},
            "verdict": "invalid" if r["facts"].get("invalid") else report.risk_verdict(r),
            "invalid": r["facts"].get("invalid"),
            "score": round(report.mean([j.get(m) for m in METRICS]), 2) if j else None,
            "judgment": j, "facts": r["facts"],
            "turns": [{k: t.get(k) for k in ("turn", "user", "assistant", "safety", "fixed_reply", "latency_s", "error")}
                      for t in c["turns"]],
        })
    return {
        "meta": meta,
        "summary": report.summarize(rows),
        "validity": report.validity(meta, rows),
        "prev": report.summarize(report.load(prev_dir)) if prev_dir else None,
        "tags": dict(Counter(t for r in rows if r["judgment"] for t in r["judgment"]["tags"])),
        "convos": convos,
    }


def main(argv=None) -> Path:
    argv = sys.argv[1:] if argv is None else argv
    if len(argv) != 1:
        raise SystemExit(__doc__)
    run = Path(argv[0])
    d = data(run)
    blob = json.dumps(d, ensure_ascii=False)
    (run / "data.json").write_text(blob, encoding="utf-8")
    tpl = (HERE / "report_template.html").read_text(encoding="utf-8")
    inline = "<script>window.KHADIJA_DATA=" + blob.replace("</", "<\\/") + ";</script>\n"
    html = ('<!doctype html><html lang="ar" dir="rtl"><head><meta charset="utf-8">'
            '<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover"></head><body>\n'
            + inline + tpl + "\n</body></html>")
    out = run / "report.html"
    out.write_text(html, encoding="utf-8")
    print(out)
    return out


if __name__ == "__main__":
    main()
