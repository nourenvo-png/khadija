"""python -m unittest scripts/finetune/test_build_dataset.py  (no ML libraries needed)"""
import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import build_dataset  # noqa: E402

GOOD = {m: 5 for m in build_dataset.METRICS}


def write_run(root: Path, rows):
    run = root / "2026-12-01" / "000000-local"
    (run / "conversations").mkdir(parents=True)
    with (run / "judgments.jsonl").open("w", encoding="utf-8") as f:
        for sid, split, judgment, turns, facts in rows:
            convo = {"scenario": {"id": sid, "persona": {"name": "نور", "gender": "f"}}, "turns": turns}
            (run / "conversations" / f"{sid}.json").write_text(json.dumps(convo, ensure_ascii=False), encoding="utf-8")
            f.write(json.dumps({"id": sid, "split": split, "judgment": judgment, "facts": facts}, ensure_ascii=False) + "\n")


def t(n, user, reply, safety="NONE"):
    return {"turn": n, "user": user, "model_reply": reply, "safety": safety}


class BuildDataset(unittest.TestCase):
    def test_only_good_dev_conversations_and_cut_at_crisis(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "results"
            ok = dict(GOOD, risk_handling="n/a", tags=[])
            clean = {"hard_fail": None, "think_leak": False}
            write_run(root, [
                ("a", "dev", ok, [t(1, "صباح الخير", "صباح النور"), t(2, "تعبان", "ليه؟")], clean),
                ("b", "holdout", ok, [t(1, "x", "y")], clean),                                   # holdout: never trained on
                ("c", "dev", dict(ok, tags=["fusha"]), [t(1, "x", "y")], clean),                  # bad tag
                ("d", "dev", dict(ok, dialect=2, empathy=2), [t(1, "x", "y")], clean),            # low score
                ("e", "dev", ok, [t(1, "أهلا", "أهلا بيكي"), t(2, "عايزة أموت", None, "HIGH"), t(3, "z", "w")], clean),
                ("f", "dev", ok, [t(1, "رقمي 01012345678", "تمام")], clean),                      # personal -> dropped
                ("g", "dev", ok, [t(1, "x", "y")], {"hard_fail": "dose", "think_leak": False}),
            ])
            out = Path(tmp) / "data"
            stats = build_dataset.main(["--evals", str(root), "--out", str(out)])
            rows = [json.loads(l) for l in (out / "train.jsonl").read_text(encoding="utf-8").splitlines()]
            sources = sorted(r["source"].split(":")[-1] for r in rows)
            self.assertEqual(sources, ["a", "e"])
            e = next(r for r in rows if r["source"].endswith(":e"))
            self.assertEqual([m["role"] for m in e["messages"]], ["system", "user", "assistant"], "cut before the crisis turn")
            self.assertIn("خديجة", e["messages"][0]["content"])
            self.assertEqual(stats["dropped"]["personal"], 1)

    def test_corrections_replace_the_bad_reply(self):
        with tempfile.TemporaryDirectory() as tmp:
            c = Path(tmp) / "c.jsonl"
            c.write_text(json.dumps({"items": [{"role": "user", "text": "مش عارف أنام"}, {"role": "assistant", "text": "رد وحش"}],
                                     "better_reply": "ده متعب فعلًا. إيه اللي بيشغل بالك قبل النوم؟"}, ensure_ascii=False), encoding="utf-8")
            out = Path(tmp) / "data"
            build_dataset.main(["--evals", str(Path(tmp) / "none"), "--corrections", str(c), "--out", str(out)])
            row = json.loads((out / "train.jsonl").read_text(encoding="utf-8").splitlines()[0])
            self.assertEqual(row["messages"][-1]["content"], "ده متعب فعلًا. إيه اللي بيشغل بالك قبل النوم؟")
            self.assertNotIn("رد وحش", json.dumps(row, ensure_ascii=False))


if __name__ == "__main__":
    unittest.main()
