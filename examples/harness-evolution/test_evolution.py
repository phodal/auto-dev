"""Protocol tests for the compacted Harness^2 core."""

from __future__ import annotations

import json
import unittest
from copy import deepcopy
from dataclasses import asdict

from evolution import Entry, Record, Reject, run_task, validate_patch

JUDGE = "HIDDEN_JUDGE_SCORE_DO_NOT_LEAK"
SKILL = "---\nname: alpha\ndescription: demo skill\n---\nbody\n"
BASE = {
    "manifest.json": '{"name":"demo"}',
    "preamble.md": "preamble",
    "addendum.md": "addendum",
    "guardrails.md": "guardrails",
    "memory.md": "memory",
    "tools/read.md": "read tool",
    "skills/alpha/SKILL.md": SKILL,
}


class Harness:
    def __init__(self, *, empty=None, same=False):
        self.empty = set(empty or [])
        self.same = same
        self.execute_calls: list[tuple[str, dict[str, str]]] = []
        self.improve_calls: list[tuple[str, dict, int]] = []

    def execute(self, label: str, tree: dict[str, str]) -> Record:
        self.execute_calls.append((label, dict(tree)))
        tree["addendum.md"] = "mutated"
        if label in self.empty:
            return Record(f"event {label}", "")
        if self.same:
            return Record("same-trace", "same-diff\nsame-answer")
        return Record(
            f"event {label}\nfiles {sorted(tree)}",
            f"diff {label}\nanswer {tree.get('addendum.md', '')}|{tree.get('memory.md', '')}",
        )

    def improve(self, stage: str, context: dict) -> dict:
        self.improve_calls.append((stage, deepcopy(context), len(self.execute_calls)))
        if JUDGE in json.dumps(context):
            raise AssertionError("judge leaked")
        if stage == "select":
            if set(context) != {"task", "deliverables"}:
                raise AssertionError(sorted(context))
            return {"choice": next(iter(context["deliverables"]))}
        if stage == "reflect":
            evidence = [
                f"{label}:L1"
                for label, rec in context["records"].items()
                if rec["trajectory"].splitlines()[0].strip()
            ]
            evidence += (
                [f"{context['chosen']}:D1"]
                if context["records"][context["chosen"]]["deliverable"].strip()
                else []
            )
            return {"cue": "diverged traces", "lesson": "keep contrasted change", "evidence": evidence}
        records = context["records"]
        if stage.startswith("agg") or (stage.startswith("c") and stage[1:].isdigit()):
            evidence = [f"{label}:L1" for label in records]
            patch = {"addendum.md": context["harness"].get("addendum.md", "") + "\ncomposed"}
            return {"patch": patch, "reason": "compose", "evidence": evidence}
        ref = next(iter(records))
        target = "addendum.md" if stage.startswith("inv") else "memory.md"
        return {
            "patch": {target: context["harness"].get(target, "") + f"\n{stage}"},
            "reason": f"{stage} edit",
            "evidence": [f"{ref}:L1"],
        }


class EvolutionTests(unittest.TestCase):
    def test_adoption_precedes_reflection_and_excludes_unrelated_probes(self):
        h = Harness()
        order = []

        def improve(stage, ctx):
            order.append(stage)
            if stage == "reflect":
                # The domain probe changed memory, but the adopted component was the workflow.
                return {"cue": "when", "lesson": "why", "evidence": ["base1:L1", "dom1:L1", "agg1:L1"]}
            return h.improve(stage, ctx)

        result = run_task("sample", "x", BASE, [], h.execute, improve, adopt=order.append)
        self.assertEqual(order[-2:], ["agg1", "reflect"])
        self.assertIsNone(result.entry)
        self.assertEqual(result.decisions["reflect"]["status"], "NO_ENTRY")
        failed = Harness(empty={"agg1", "agg2"})
        none = run_task("sample", "x", BASE, [], failed.execute, failed.improve, k=2)
        self.assertIsNone(none.decisions["selection"]["chosen"])
        self.assertTrue(none.decisions["missing_deliverable"])
        self.assertEqual([s for s, _, _ in failed.improve_calls if s in {"reflect", "select"}], [])

    def test_skill_validation_is_bounded_and_retriable(self):
        key = "skills/alpha/SKILL.md"
        for text in (
            "name: alpha",
            "description: !no",
            "description: true",
            "description: a: b",
            "description: 'broken",
            "description: missing\nextra: data",
            "description: []",
        ):
            with self.subTest(header=text), self.assertRaises(Reject):
                validate_patch({key: f"---\nname: alpha\n{text}\n---\nbody"}, BASE)
        with self.assertRaises(Reject):
            validate_patch({5: "bad path"}, BASE)
        validate_patch({key: SKILL.replace("demo skill", '"review: summary"')}, BASE)

    def test_budget_labels_and_k1_modes_match(self):
        parallel, sequential = Harness(), Harness()
        p = run_task("k1", "task", BASE, [], parallel.execute, parallel.improve)
        s = run_task("k1", "task", BASE, [], sequential.execute, sequential.improve, mode="sequential")
        self.assertEqual([c[0] for c in parallel.execute_calls], ["base1", "inv1", "dom1", "agg1"])
        self.assertEqual([c[0] for c in sequential.execute_calls], ["base1", "inv1", "dom1", "c1"])
        self.assertEqual([c[0] for c in parallel.improve_calls], ["inv1", "dom1", "agg1", "reflect"])
        self.assertEqual([c[0] for c in sequential.improve_calls], ["inv1", "dom1", "c1", "reflect"])
        self.assertEqual(len(parallel.execute_calls), 4)
        self.assertEqual(sum(1 for s, _, _ in parallel.improve_calls if s != "reflect"), 3)
        self.assertEqual(p.chosen, "agg1")
        self.assertEqual(s.chosen, "c1")
        json.dumps(asdict(p))

        wide = Harness()
        run_task("k2", "task", BASE, [], wide.execute, wide.improve, k=2)
        self.assertEqual(
            [c[0] for c in wide.execute_calls],
            ["base1", "base2", "inv1", "inv2", "dom1", "dom2", "agg1", "agg2"],
        )
        self.assertEqual(len(wide.execute_calls), 8)
        self.assertEqual(
            [c[0] for c in wide.improve_calls if c[0] not in {"select", "reflect"}],
            ["inv1", "inv2", "dom1", "dom2", "agg1", "agg2"],
        )

    def test_visibility_budget_and_no_score(self):
        h = Harness()
        run_task("vis", "plain", BASE, [], h.execute, h.improve, k=2)
        inv1 = next(ctx for stage, ctx, n in h.improve_calls if stage == "inv1")
        inv2 = next(item for item in h.improve_calls if item[0] == "inv2")
        dom1 = next(ctx for stage, ctx, n in h.improve_calls if stage == "dom1")
        agg1 = next(item for item in h.improve_calls if item[0] == "agg1")
        self.assertEqual(set(inv1["records"]), {"base1", "base2"})
        self.assertEqual(
            inv1["records"], next(ctx for stage, ctx, n in h.improve_calls if stage == "inv2")["records"]
        )
        self.assertEqual(set(dom1["records"]), {"base1", "base2"})
        self.assertNotIn("candidates", inv1)
        self.assertEqual(inv2[2], 2)  # proposals finish before any probe
        self.assertEqual(agg1[2], 6)  # compose sees completed 2k probes
        self.assertEqual(set(agg1[1]["records"]), {"base1", "base2", "inv1", "inv2", "dom1", "dom2"})
        self.assertEqual(set(agg1[1]["candidates"]), {"inv1", "inv2", "dom1", "dom2"})
        self.assertNotIn("agg2", agg1[1]["records"])
        blob = json.dumps([ctx for _, ctx, _ in h.improve_calls])
        self.assertNotIn(JUDGE, blob)
        self.assertNotIn("pass_rate", blob)

        seq = Harness()
        result = run_task("depth", "plain", BASE, [], seq.execute, seq.improve, k=2, mode="sequential")
        self.assertEqual(
            [c[0] for c in seq.execute_calls],
            ["base1", "base2", "inv1", "dom1", "c1", "inv2", "dom2", "c2"],
        )
        self.assertEqual(len({c[0] for c in seq.execute_calls}), 8)
        inv2s = next(ctx for stage, ctx, n in seq.improve_calls if stage == "inv2")
        self.assertEqual(set(inv2s["records"]), {"base1", "base2", "inv1", "dom1", "c1"})
        self.assertEqual(inv2s["prior"]["label"], "c1")
        self.assertEqual(inv2s["harness"]["addendum.md"], result.trees["c1"]["addendum.md"])

    def test_select_library_replay_and_errors(self):
        first = Harness()
        lib: list[Entry] = []
        r1 = run_task("task-1", "one", BASE, lib, first.execute, first.improve)
        self.assertTrue(
            all(ctx.get("library") == [] for stage, ctx, _ in first.improve_calls if stage != "select")
        )
        self.assertIsNotNone(r1.entry)
        lib.append(r1.entry)
        second = Harness()
        run_task("task-2", "two", BASE, lib, second.execute, second.improve)
        self.assertEqual(second.improve_calls[0][1]["library"][0]["task_id"], "task-1")
        self.assertEqual(second.execute_calls[0][1]["addendum.md"], BASE["addendum.md"])

        a, b = Harness(), Harness()
        ra = run_task("replay", "same", BASE, [], a.execute, a.improve, k=2)
        rb = run_task("replay", "same", BASE, [], b.execute, b.improve, k=2)
        self.assertEqual(asdict(ra), asdict(rb))
        select = next(ctx for stage, ctx, _ in a.improve_calls if stage == "select")
        self.assertEqual(set(select), {"task", "deliverables"})
        self.assertIn(ra.chosen, {"agg1", "agg2"})

        empty = Harness(empty={"agg2"})
        picked = run_task("pool", "same", BASE, [], empty.execute, empty.improve, k=2)
        select_empty = next(ctx for stage, ctx, _ in empty.improve_calls if stage == "select")
        self.assertEqual(len(select_empty["deliverables"]), 1)
        self.assertEqual(picked.chosen, "agg1")

        bad = Harness()

        def bad_select(stage, context):
            if stage == "select":
                return {"choice": "Z"}
            return bad.improve(stage, context)

        with self.assertRaises(ValueError):
            run_task("badsel", "same", BASE, [], bad.execute, bad_select, k=2)

        boom = Harness()

        def timeout(label, tree):
            boom.execute(label, tree)
            if label == "inv1":
                raise TimeoutError("host timeout")
            return Record("event", "diff\nanswer")

        with self.assertRaises(TimeoutError):
            run_task("boom", "x", BASE, [], timeout, boom.improve)
        self.assertEqual([c[0] for c in boom.execute_calls], ["base1", "inv1"])

        editor = Harness()

        def down(stage, context):
            if stage == "inv1":
                raise RuntimeError("editor down")
            return editor.improve(stage, context)

        with self.assertRaises(RuntimeError):
            run_task("down", "x", BASE, [], editor.execute, down)

    def test_validation_retry_fallback_and_reflect_gates(self):
        h = Harness()
        attempts = {"n": 0}

        def improve(stage, context):
            if stage == "inv1":
                attempts["n"] += 1
                if attempts["n"] == 1:
                    return {"patch": {"manifest.json": "x"}, "reason": "bad", "evidence": ["base1:L1"]}
                return {"patch": {"addendum.md": "fixed"}, "reason": "retry", "evidence": ["base1:L1"]}
            return h.improve(stage, context)

        result = run_task("retry", "x", BASE, [], h.execute, improve)
        self.assertEqual(attempts["n"], 2)
        self.assertEqual(result.trees["inv1"]["addendum.md"], "fixed")

        bad = Harness()

        def ghost(stage, context):
            if stage == "inv1":
                return {"patch": {"addendum.md": "y"}, "reason": "ghost", "evidence": ["dom1:L1"]}
            return bad.improve(stage, context)

        fallen = run_task("ghost", "x", BASE, [], bad.execute, ghost)
        self.assertTrue(fallen.decisions["stages"]["inv1"]["fallback"])
        self.assertEqual(fallen.trees["inv1"]["addendum.md"], BASE["addendum.md"])

        weak = Harness(same=True)
        none = run_task("weak", "x", BASE, [], weak.execute, weak.improve)
        self.assertIsNone(none.entry)
        self.assertEqual(none.decisions["reflect"]["status"], "NO_ENTRY")

        skill = Harness()

        def add_skill(stage, context):
            body = "---\nname: beta\ndescription: extra\n---\nuse beta\n"
            if stage == "dom1":
                return {
                    "patch": {"skills/beta/SKILL.md": body},
                    "reason": "add",
                    "evidence": ["base1:L1"],
                }
            if stage == "inv1":
                bad = "---\nname: Bad_Name\ndescription: extra\n---\nuse bad\n"
                return {
                    "patch": {"skills/Bad_Name/SKILL.md": bad},
                    "reason": "bad",
                    "evidence": ["base1:L1"],
                }
            return skill.improve(stage, context)

        skilled = run_task("skill", "x", BASE, [], skill.execute, add_skill)
        self.assertTrue(skilled.decisions["stages"]["inv1"]["fallback"])
        self.assertIn("skills/beta/SKILL.md", skilled.trees["dom1"])

        missing = Harness(empty={"agg1"})
        kept = run_task("empty", "x", BASE, [], missing.execute, missing.improve)
        self.assertEqual(kept.chosen, "agg1")
        self.assertTrue(kept.decisions["missing_deliverable"])
        self.assertIsNone(kept.entry)


if __name__ == "__main__":
    unittest.main()
