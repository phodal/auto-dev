"""Offline conformance. Real CLI/JVM and tools, simulated completions, no network provider."""

import json
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from decimal import Decimal
from importlib.util import find_spec
from pathlib import Path

from autodev import CLI, Executor, export, read_tree, save
from editor import evidence
from evolution import Record
from fixtures import ORDERS as CASES
from fixtures import checks, fixture
from judge import check_script, evaluate, validate
from provider import RESERVE, Budget, credential
from run import input_stream, library, read, suite


class Simulated:
    def __init__(self):
        self.inputs = {}

    def executor(self, label, request):
        self.inputs.setdefault(label, []).append(request)
        system = request["messages"][0]["content"]
        turn = len(self.inputs[label])
        if turn == 1:
            name, args = "read", {"path": "SPEC.md"}
        elif turn == 2:
            name, args = "write", {"path": "src/solution.mjs", "content": "// simulated\n"}
        elif turn == 3 and "REREAD" in system:
            name, args = "read", {"path": "src/solution.mjs"}
        else:
            name = None
        if name:
            delta = {
                "tool_calls": [
                    {
                        "index": 0,
                        "id": f"call{turn}",
                        "type": "function",
                        "function": {"name": name, "arguments": json.dumps(args)},
                    }
                ]
            }
        else:
            delta = {"content": "模拟交付"}
        event = {
            "choices": [{"index": 0, "delta": delta, "finish_reason": "tool_calls" if name else "stop"}]
        }
        return ("data: " + json.dumps(event) + "\n\ndata: [DONE]\n\n").encode()

    def editor(self, label, instruction, data):
        self.inputs[label] = data
        stage = label.split("/")[-1].split(".")[0]
        if stage == "select":
            return {"choice": next(iter(data["deliverables"]))}
        if stage in ("reflect", "experience"):
            reply = {
                "cue": "INPUT_CUE",
                "lesson": "CHECK_READ",
                "evidence": ["base1:L1", "inv1:L5", "agg1:L5"],
            }
            if stage == "experience":
                reply.update(evidence="reference vs. final", confidence="medium")
            return reply
        reply = {"patch": {"addendum.md": "REREAD"}, "reason": "CHECK", "evidence": ["base1:L1"]}
        if stage.startswith("agg"):
            reply["evidence"].append("inv1:L5")
        return reply


class LabTest(unittest.TestCase):
    def test_repeated_reads_are_lossless_and_keep_line_ids(self):
        source = "".join(f"record line {i}\r\n" for i in range(80))
        changed = source.replace("record line 35", "changed\nsection") + "tail"
        payload = {"content": [{"text": changed, "type": "text"}], "structuredContent": changed}
        trace = '[ACTION] 4 read {"path":"./file"}\n\n[OBSERVATION] 4 ' + json.dumps(payload)
        lines = evidence("inv1", {"trajectory": trace, "deliverable": "ok"}, {"file": source})
        self.assertEqual(list(lines), ["inv1:L1", "inv1:L3", "inv1:D1"])
        result = lines["inv1:L3"].split(" ", 2)[2]
        self.assertLess(len(result), len(json.dumps(payload)))
        chunks = json.loads(result)["content"][0]["text"]
        restored = "".join(
            p if isinstance(p, str) else "".join(source.splitlines(True)[p["first"] - 1 : p["last"]])
            for p in chunks
        )
        self.assertEqual(restored, changed)

    @unittest.skipUnless(find_spec("harness2"), "上游调度对照需 PYTHONPATH 指向 harness2")
    def test_upstream_transport_failure_stops_before_composition(self):
        import upstream

        calls = []

        def execute(label, tree):
            if label == "inv1":
                raise TimeoutError("transport error")
            return Record("seen", "artifact")

        def send(label, instruction, data):
            calls.append(label)
            return {"patch": {}, "reason": "keep"}

        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp)
            with self.assertRaisesRegex(TimeoutError, "transport error"):
                upstream.compare(
                    folder / "trial",
                    folder / "library",
                    fixture(CASES[0]),
                    {"addendum.md": ""},
                    execute,
                    send,
                )
            self.assertFalse(any(c.startswith(("agg", "experience")) for c in calls))

    def test_source_is_explicit_and_path_limited(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "tasks.json"
            row = {
                "domain": "sample",
                "name": "trial",
                "prompt": "修复程序",
                "source": {"src/example.py": "pass"},
            }
            save(path, [row])
            self.assertEqual(input_stream(path)[0].domain, "sample")
            for bad in (
                row | {"score": 42},
                row | {"domain": "../oops"},
                row | {"source": {".env": "secret"}},
                row | {"source": {"./hidden": "test"}},
                row | {"source": {"/tmp/escape": "test"}},
            ):
                save(path, [bad])
                with self.assertRaises(ValueError):
                    input_stream(path)
            path.write_text("DEEPSEEK_API_KEY=fixture\nAUTODEV3_BASE_URL=https://example.invalid\n")
            with self.assertRaises(ValueError):
                credential(path)

    def test_each_node_fixture_separates_the_original_and_the_reference(self):
        with tempfile.TemporaryDirectory() as tmp:
            for name in CASES:
                task = fixture(name)
                for script, expected in checks(name):
                    original = check_script(task.source, script, expected)
                    self.assertFalse(original["reason"])
                    self.assertLess(original["passed"], expected)
                    if name == "order-checks":
                        continue
                    reference = task.source | {
                        "src/solution.mjs": (script.parent / "reference.mjs").read_text()
                    }
                    self.assertEqual(evaluate(task, reference, Path(tmp) / name)["passed"], expected)
                    self.assertEqual(
                        evaluate(task, reference | {"SPEC.md": ""}, Path(tmp) / name)["passed"], 0
                    )

    def test_atomic_budget(self):
        with tempfile.TemporaryDirectory() as tmp:
            file = Path(tmp) / "ledger.sqlite"
            b = Budget(file, Decimal(RESERVE * 2) / 10**9)

            def attempt(i):
                try:
                    return b.reserve("group/" + str(i))
                except RuntimeError:
                    return None

            with ThreadPoolExecutor(8) as pool:
                tickets = [x for x in pool.map(attempt, range(10)) if x]
            self.assertEqual(2, len(tickets))
            b.settle(
                tickets[0], "test", {"prompt_tokens": 500, "completion_tokens": 1, "total_tokens": 501}
            )
            self.assertEqual(1, b.totals()["unsettled"])
            self.assertEqual(RESERVE + 151200, b.totals("group/")["nanodollars"])
            with self.assertRaises(ValueError):
                Budget(file, Decimal(5))
            with self.assertRaises(ValueError):
                Budget(file, Decimal(6))
            b.settle(
                tickets[1],
                "test",
                {
                    "prompt_tokens": 400,
                    "completion_tokens": 1,
                    "total_tokens": 401,
                    "prompt_cache_hit_tokens": 250,
                },
            )
            self.assertEqual(151200 + 150 * 300 + 250 * 6 + 1200, b.totals()["peak_nanodollars"])
            ticket = b.reserve("unconfirmed")
            with self.assertRaises(RuntimeError):
                b.settle(
                    ticket,
                    "test",
                    {
                        "prompt_tokens": 1,
                        "completion_tokens": 1,
                        "total_tokens": 2,
                        "prompt_cache_hit_tokens": 2,
                    },
                )
            self.assertEqual(RESERVE, b.totals("unconfirmed")["peak_nanodollars"])

    @unittest.skipUnless(CLI.is_file(), "请先运行 ./gradlew :cli:installDist")
    def test_two_tasks_isolated_cli(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp).resolve() / "trial"
            tasks = [fixture(t) for t in CASES[:2]]
            provider = Simulated()
            rows = suite(folder, provider, tasks, ["full", "empty"])
            for row in rows:
                self.assertEqual(row["results"]["base"]["tools"], ["read", "write"])
                self.assertEqual(row["results"]["full"]["tools"], ["read", "write", "read"])
                self.assertEqual(row["results"]["empty"]["before"], [])
            self.assertEqual(rows[0]["results"]["full"]["before"], [])
            self.assertEqual(rows[1]["results"]["full"]["before"], [tasks[0].name])
            root = folder / "stream-1"
            entries = library(root / "library/full/coding")
            self.assertEqual(len(entries), 2)
            self.assertEqual(entries[0].harness, read_tree(root / tasks[0].name / "full/agg1/harness"))
            self.assertEqual(read(folder / "plan.json")["model"], "simulated")
            for label, payload in provider.inputs.items():
                actual = json.dumps(payload, ensure_ascii=False)
                for name in CASES:
                    for file, _ in checks(name):
                        self.assertNotIn(file.read_text().split("test(")[1][:34], actual)
                self.assertNotIn("EXPERIENCE.md", actual)
                if "/edit/" not in label:
                    self.assertNotIn("INPUT_CUE", actual)
                    self.assertNotIn("CHECK_READ", actual)
                    self.assertNotIn("budget.sqlite", actual)
                if "/base/" in label:
                    self.assertNotIn("REREAD", actual)
                if tasks[1].name + "/full/edit/" in label:
                    self.assertIn("INPUT_CUE", actual)
            self.assertEqual(fixture(tasks[0].name), tasks[0])
            validate(folder)
            replay = Simulated()
            paired = suite(folder.parent / "paired", replay, tasks, [], references=folder)
            self.assertEqual(replay.inputs, {})
            self.assertEqual(rows[0]["results"]["base"], paired[0]["results"]["base"])
            (root / rows[0]["results"]["full"]["selected"] / "deliverable.txt").write_text("替换交付物")
            with self.assertRaises(ValueError):
                validate(folder)
            with self.assertRaises(ValueError):
                validate(folder.parent / "unsealed")

    @unittest.skipUnless(CLI.is_file(), "请先运行 ./gradlew :cli:installDist")
    def test_cli_stops_at_turn_limit_without_inventing_a_delivery(self):
        class Loop(Simulated):
            def executor(self, label, request):
                return super().executor(str(len(self.inputs)), request)

        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp).resolve()
            task = fixture(CASES[0])
            base = export(folder / "initial", task.source)
            provider = Loop()
            record = Executor(folder / "out", task, provider, "simulation")("base1", base)
            self.assertEqual(len(provider.inputs), 14)
            self.assertIn("[ERROR]", record.trajectory)
            self.assertFalse(record.deliverable)
            self.assertFalse(read(folder / "out/base1/run.json")["delivered"])

    @unittest.skipUnless(
        CLI.is_file() and find_spec("harness2"), "上游调度对照需 PYTHONPATH 指向 harness2"
    )
    def test_upstream(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp).resolve() / "trial"
            rows = suite(folder, Simulated(), [fixture(CASES[0])], ["upstream", "repeat"])
            self.assertEqual(rows[0]["results"]["upstream"]["after"], [CASES[0]])
            self.assertEqual(len(rows[0]["results"]["repeat"]["executions"]), 3)


if __name__ == "__main__":
    unittest.main()
