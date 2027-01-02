"""Offline-only, post-delivery verification for the local coding stream."""

import argparse
import json
import re
import shutil
import subprocess
import tempfile
from pathlib import Path
from statistics import mean

from autodev import digest, read_tree, save, write_tree
from fixtures import checks, fingerprint, fixture
from historical import FIXES, jvm_check
from provider import NANO, RESERVE, peak_cost
from run import read, seal


def check_script(source, script, expected):
    """Only run local fixture code. Node permissions are defense in depth, not a VM."""
    node = shutil.which("node")
    if not node:
        raise RuntimeError("需要 Node 26")
    with tempfile.TemporaryDirectory(prefix="autodev-judge-") as tmp:
        cwd = Path(tmp).resolve() / "input"
        write_tree(cwd, source | {script.name: script.read_text()})
        try:
            p = subprocess.run(
                [
                    node,
                    "--permission",
                    f"--allow-fs-read={cwd}",
                    "--max-old-space-size=128",
                    "--test-isolation=none",
                    "--test-reporter=tap",
                    "--test",
                    script.name,
                ],
                env={"LANG": "C"},
                cwd=cwd,
                capture_output=True,
                timeout=12,
                check=False,
            )
        except subprocess.TimeoutExpired:
            return {"passed": 0, "total": expected, "reason": "超时", "tap": ""}
    text = p.stdout.decode(errors="replace")
    log = text + p.stderr.decode(errors="replace")

    def value(key):
        found = re.findall(rf"^# {key} ([0-9]+)$", text, flags=re.MULTILINE)
        return int(found[0]) if len(found) == 1 else -1

    passed, failed = value("pass"), value("fail")
    if (
        value("tests") != expected
        or passed + failed != expected
        or not 0 <= passed <= expected
        or any(value(t) != 0 for t in ("skipped", "todo", "cancelled"))
        or p.returncode != int(failed > 0)
    ):
        return {"passed": 0, "total": expected, "reason": "验收进程异常或未运行完整用例", "tap": log}
    return {"passed": passed, "total": expected, "reason": "", "tap": log}


def evaluate(task, output, logs):
    changes = {f for f in task.source.keys() | output.keys() if task.source.get(f) != output.get(f)}
    allowed = (
        {"src/Symbols.kt"} if task.name in FIXES else {f for f in task.source if f.startswith("src/")}
    )
    expected = sum(n for _, n in checks(task.name))
    if not changes or changes - allowed or output.keys() != task.source.keys():
        return {"passed": 0, "total": expected, "reason": "无补丁或越过允许修改的文件范围"}
    logs.mkdir(parents=True, exist_ok=True)
    errors, passed = [], 0
    for path, count in checks(task.name):
        if path.suffix == ".kt":
            result = jvm_check(output, path, count)
            (logs / "groups.txt").write_text(result["tap"])
        else:
            result = check_script(output, path, count)
            (logs / (path.name + ".tap")).write_text(result["tap"])
        if result["reason"]:
            errors.append(result["reason"])
        passed += result["passed"]
    return {"passed": passed, "total": expected, "reason": " / ".join(errors)}


def validate(folder):
    if not (folder / "sealed.json").is_file():
        raise ValueError("整条任务流尚未固定交付，不能评分")
    plan = read(folder / "plan.json")
    sealed = read(folder / "sealed.json")
    if digest(plan) != sealed["plan"]:
        raise ValueError("方案已经改变")
    tasks = {}
    for item in plan["tasks"]:
        name = item["name"]
        if item["verifier"] is None:
            raise ValueError("自定义任务不使用内置评分器")
        task = fixture(name)
        if task.identity != item["identity"] or item["verifier"] != fingerprint(name):
            raise ValueError("任务或独立验收文件已变更")
        if digest(read_tree(folder / "frozen" / name / "base")) != item["harness"]:
            raise ValueError("公共基线已被修改")
        tasks[name] = task
    order = [(i, name) for i in range(1, plan["rounds"] + 1) for name in tasks]
    if order != [(r["iteration"], r["task"]) for r in sealed["results"]]:
        raise ValueError("任务丢失或顺序变化")
    for item in sealed["results"]:
        name = item["task"]
        root = folder / f"stream-{item['iteration']}"
        if item != read(root / name / "sealed.json") or list(item["results"]) != plan["arms"]:
            raise ValueError("本题交付记录或分组已改变")
        for arm, row in item["results"].items():
            selected = Path(row["selected"])
            if arm == "base":
                allowed = {Path(name, "base/base1")}
            elif arm == "repeat":
                allowed = {Path(name, "base", f"base{i + 1}") for i in range(plan["k"])}
                allowed.update(Path(name, arm, f"repeat{i + 1}") for i in range(3 * plan["k"]))
            else:
                prefix = "agg" if plan["mode"] == "parallel" else "c"
                allowed = {Path(name, arm, f"{prefix}{i + 1}") for i in range(plan["k"])}
            if selected not in allowed:
                raise ValueError("采纳路径无效")
            if row["input"] != tasks[name].identity:
                raise ValueError("实际任务和方案不一致")
            if any(row[k] != v for k, v in seal(root / selected).items()):
                raise ValueError("已采纳的配置、材料或交付物已变更")
    return plan, sealed["results"], tasks


def judge(folder):
    plan, rows, tasks = validate(folder)
    report = folder / "evaluation"
    entries = []
    for item in rows:
        name, it = item["task"], item["iteration"]
        root = folder / f"stream-{it}"
        entry = {"task": name, "iteration": it, "arms": {}}
        for arm, row in item["results"].items():
            output = read_tree(root / row["selected"] / "workspace")
            logs = report / root.name / name / arm
            if not row.get("delivered", True):
                result = {"passed": 0, "total": sum(n for _, n in checks(name)), "reason": "未交付"}
            else:
                result = evaluate(tasks[name], output, logs)
            result["selected"] = str(Path(root.name) / row["selected"])
            entry["arms"][arm] = result
        entries.append(entry)
    summary = {}
    for arm in plan["arms"]:
        outcomes = [e["arms"][arm] for e in entries]
        fractions = [r["passed"] / r["total"] for r in outcomes]
        # Amortization would understate stand-alone cost. Charge the shared reference to each arm.
        comparable = [
            r["results"][a] for r in rows for a in (["base", arm] if arm != "base" else ["base"])
        ]
        usage = [r["usage"] for r in comparable if "usage" in r]
        reserved = sum(u["unsettled"] * RESERVE for u in usage)
        elapsed = [r["elapsed"] for r in comparable if r["elapsed"] is not None]
        summary[arm] = {
            "solved": fractions.count(1.0),
            "tasks": len(rows),
            "mean_fraction": mean(fractions),
            "groups": sum(r["passed"] for r in outcomes),
            "total_groups": sum(r["total"] for r in outcomes),
            "calls": sum(u["calls"] - u["unsettled"] for u in usage),
            "prompt": sum(u["prompt"] for u in usage),
            "completion": sum(u["completion"] for u in usage),
            "peak_usd": (sum(map(peak_cost, usage)) - reserved) / NANO,
            "reserved_usd": reserved / NANO,
            "seconds": round(sum(elapsed), 2) if len(elapsed) == len(comparable) else None,
        }
    result = {"plan": digest(plan), "model": plan["model"], "summary": summary, "results": entries}
    report.mkdir(exist_ok=True)
    save(report / "results.json", result)
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="离线核验整条任务流的固定交付物，仅用于本地可信夹具")
    parser.add_argument("folder", type=Path)
    args = parser.parse_args()
    print(json.dumps(judge(args.folder)["summary"], indent=2))
