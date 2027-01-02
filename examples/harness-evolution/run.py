"""Run and seal paired AutoDev experiments. No test execution or grading here."""

import argparse
import json
import os
import re
import shutil
import time
from concurrent.futures import ThreadPoolExecutor
from dataclasses import asdict
from decimal import Decimal
from pathlib import Path
from secrets import token_hex

from autodev import (
    CLI,
    HERE,
    Executor,
    Task,
    digest,
    export,
    materialise,
    read_tree,
    save,
)
from editor import Editor
from evolution import Entry, Record, blind_choice, run_task
from fixtures import CASES, ORDERS, fingerprint, fixture
from provider import MODEL, Budget, Flash, credential

ID = re.compile(r"[a-z0-9]+(?:-[a-z0-9]+)*")


def read(path):
    return json.loads(path.read_text())


def input_stream(path):
    """Only explicit text snapshots can cross the provider boundary. Never crawl a user's repository."""
    if path.is_symlink() or not path.is_file() or path.stat().st_size > 8_000_000:
        raise ValueError("任务流必须是小于 8 MB 的普通 JSON 文件")
    rows = read(path)
    if not isinstance(rows, list) or not rows:
        raise ValueError("任务流需要非空数组")
    tasks = []
    for item in rows:
        if not isinstance(item, dict) or set(item) != {"name", "domain", "prompt", "source"}:
            raise ValueError("每题只接受 name、domain、prompt 和 source")
        task = Task(**item)
        if not all(
            isinstance(v, str) and len(v) <= 64 and ID.fullmatch(v) for v in (task.domain, task.name)
        ):
            raise ValueError("任务名和领域名使用小写字母、数字和连字符")
        if (
            not isinstance(task.prompt, str)
            or not task.prompt.strip()
            or not isinstance(task.source, dict)
        ):
            raise ValueError("请提供任务正文及源文件映射")
        for name, body in task.source.items():
            if (
                not isinstance(body, str)
                or not name
                or "\\" in name
                or ":" in name
                or any(not p or p.startswith(".") for p in name.split("/"))
            ):
                raise ValueError("源材料仅接受相对路径和明确提供的文本，不允许隐藏文件或工作区配置")
        if (
            not 1 <= len(task.source) <= 128
            or sum(len(t.encode()) for t in task.source.values()) > 100_000
        ):
            raise ValueError("每题最多 128 个文件，合计 100 KB")
        tasks.append(task)
    if len({task.name for task in tasks}) != len(tasks):
        raise ValueError("任务名不可重复")
    return tasks


def append_entry(folder, entry):
    """The index is the publication boundary. Incomplete entries aren't visible."""
    dest = folder / entry.task_id
    tree = materialise(dest / "harness", entry.harness)
    data = asdict(entry)
    del data["harness"]
    save(dest / "entry.json", dict(data, digest=digest(tree)))
    (dest / "EXPERIENCE.md").write_text(
        f"# {entry.task_id}\n\n{entry.cue}\n\n{entry.lesson}\n\n证据 " + "、".join(entry.evidence) + "\n"
    )
    index = folder / "index.json"
    ids = read(index) if index.exists() else []
    temp = folder / "index.tmp"
    save(temp, ids + [entry.task_id])
    temp.replace(index)


def library(folder):
    entries = []
    index = folder / "index.json"
    for name in read(index) if index.exists() else []:
        if not isinstance(name, str) or not ID.fullmatch(name):
            raise ValueError("未知的经验库条目")
        data = read(folder / name / "entry.json")
        tree = read_tree(folder / name / "harness")
        if data["task_id"] != name or data.pop("digest") != digest(tree):
            raise ValueError("经验库与采纳的配置不匹配")
        entries.append(Entry(**data, harness=tree))
    return entries


def seal(folder):
    """Bind the replay evidence to the adopted workspace and installed harness."""
    meta = read(folder / "run.json")
    for name, key in (("workspace", "output"), ("harness", "harness")):
        if digest(read_tree(folder / name)) != meta[key]:
            raise ValueError("执行产物在交付前已经改变")
    return {
        **meta,
        "delivery": digest((folder / "deliverable.txt").read_text()),
        "trajectory": digest((folder / "trajectory.txt").read_text()),
    }


def run_arm(arm, folder, task, provider, prefix, base, references, k, mode):
    started = time.monotonic()
    home = folder / task.name / arm
    lib = folder / "library" / arm / task.domain
    ledger_key = prefix + "/" + arm
    solver = Executor(home, task, provider, ledger_key)
    calls = []

    def execute(label, tree):
        if label in references:
            if tree != base:
                raise ValueError("组间参考配置不一致")
            return references[label]
        result = solver(label, tree)
        calls.append(label)
        return result

    def send(label, instruction, data):
        return provider.editor(ledger_key + "/edit/" + label, instruction, data)

    before, after, locked, entry = [], [], {}, None

    def adopt(label):
        locked.update(seal(home / label))
        save(home / "delivery.json", {"label": label, **locked})

    editor = Editor(home / "editor", task, send)
    if arm == "upstream":
        import upstream

        chosen, before, after = upstream.compare(home / "method", lib.parent, task, base, execute, send)
    elif arm == "repeat":
        # Same number of solver runs as the recursive arms, then one blind pick.
        outputs = dict(references)
        for i in range(3 * k):
            label = f"repeat{i + 1}"
            outputs[label] = execute(label, base)
        decisions = {"retries": []}
        chosen = blind_choice(task.name, task.prompt, outputs, editor, decisions)
        save(home / "decisions.json", decisions)
    else:
        entries = library(lib) if arm == "full" else []
        before = [entry.task_id for entry in entries]
        result = run_task(
            task.name, task.prompt, base, entries, execute, editor, k=k, mode=mode, adopt=adopt
        )
        chosen = result.chosen
        save(home / "decisions.json", result.decisions)
        if arm == "full":
            entry = result.entry
    if len(set(calls)) != 3 * k or len(calls) != 3 * k:
        raise RuntimeError(f"{arm} 探测或交付未完整执行")
    selected = (home.parent / "base" if chosen in references else home) / chosen
    final = seal(selected)
    if locked and final != locked:
        raise ValueError("反思期间交付物发生了变化，未更新经验库")
    if arm == "full":
        if entry:
            append_entry(lib, entry)
        after = [e.task_id for e in library(lib)]
    elapsed = round(time.monotonic() - started, 3)
    output = dict(
        selected=selected.relative_to(folder).as_posix(),
        before=before,
        after=after,
        executions=sorted(calls),
        elapsed=elapsed,
        **final,
    )
    save(home / "adoption.json", output)
    return output


def suite(
    folder,
    provider,
    tasks,
    arms,
    *,
    k=1,
    mode="parallel",
    rounds=1,
    workers=2,
    references=None,
    custom=False,
):
    if "upstream" in arms:
        import upstream

        if k != 1 or mode != "parallel":
            raise ValueError("上游配对目前仅支持 parallel k=1")
        upstream.check_version()
    if not 1 <= rounds <= 10 or not 1 <= k <= 5 or not CLI.is_file():
        raise ValueError("需要安装 CLI，轮数在 1 至 10，k 在 1 至 5")
    folder = folder.resolve()
    folder.mkdir(parents=True, mode=0o700)
    keys = {t.name: export(folder / "frozen" / t.name, t.source) for t in tasks}
    token = token_hex(6)
    plan = {
        "token": token,
        "model": MODEL if isinstance(provider, Flash) else "simulated",
        "primary": None if custom else "all test groups pass per task within the allowed edit scope",
        "secondary": None
        if custom
        else "macro mean of passed group fractions, calls, tokens, elapsed seconds",
        "tasks": [
            {
                "name": t.name,
                "identity": t.identity,
                "harness": digest(keys[t.name]),
                "verifier": None if custom else fingerprint(t.name),
                "domain": t.domain,
            }
            for t in tasks
        ],
        "arms": ["base", *arms],
        "k": k,
        "mode": mode,
        "rounds": rounds,
        "implementation": digest(
            {p.name: p.read_text() for p in HERE.glob("*.py") if not p.name.startswith("test_")}
        ),
        "upstream": upstream.REVISION if "upstream" in arms else None,
    }
    if references is not None:
        prior = read(references / "plan.json")
        previous_tasks = [dict(t) for t in prior["tasks"]]
        for prev in previous_tasks:
            # Early local fixture plans predate the explicit domain field.
            if not custom and "domain" not in prev:
                prev["domain"] = fixture(prev["name"]).domain
        if (
            k != 1
            or previous_tasks != plan["tasks"]
            or any(prior[key] != plan[key] for key in ("model", "k", "rounds"))
        ):
            raise ValueError("复用参考执行时必须匹配模型、任务流、验收版本、基线和 k=1")
        if read(references / "sealed.json")["plan"] != digest(prior):
            raise ValueError("原方案发生了变化")
        plan["references"] = digest(prior)
    save(folder / "plan.json", plan)
    return run_stream(folder, provider, tasks, keys, plan, workers, references)


def reuse_reference(previous, home, task, base):
    # Only the sealed H0 run is eligible. Never import any library, judgment or other arm.
    original = previous / "base/base1"
    saved = read(previous / "sealed.json")["results"]["base"]
    if saved["input"] != task.identity or saved["harness"] != digest(base):
        raise ValueError("存档中的参考执行与本次输入不一致")
    dest = home / "base/base1"
    shutil.copytree(original, dest, symlinks=True)
    if any(saved[key] != value for key, value in seal(dest).items()):
        raise ValueError("参考记录与固定交付不一致")
    return Record((dest / "trajectory.txt").read_text(), (dest / "deliverable.txt").read_text()), saved


def run_stream(folder, provider, tasks, keys, plan, workers, references=None):
    token, arms = plan["token"], plan["arms"][1:]
    k, mode, rounds = plan["k"], plan["mode"], plan["rounds"]
    results = []
    for iteration in range(1, rounds + 1):
        root = folder / f"stream-{iteration}"
        for task in tasks:
            prefix = f"{token}/{iteration}/{task.name}"
            home = root / task.name
            print(f"第 {iteration} 轮 {task.name} 参考执行", flush=True)
            base = keys[task.name]
            if references is not None:
                ref, saved = reuse_reference(references / root.name / task.name, home, task, base)
                refs = {"base1": ref}
            else:
                reference = Executor(home / "base", task, provider, prefix + "/base")
                refs = {f"base{i}": reference(f"base{i}", base) for i in range(1, k + 1)}
            chosen = home / "base/base1"
            baseline = seal(chosen)
            row = {
                "base": dict(
                    selected=chosen.relative_to(root).as_posix(),
                    before=[],
                    after=[],
                    executions=list(refs),
                    elapsed=baseline["seconds"],
                    **baseline,
                )
            }
            with ThreadPoolExecutor(max_workers=workers) as pool:
                futures = {
                    a: pool.submit(run_arm, a, root, task, provider, prefix, base, refs, k, mode)
                    for a in arms
                }
                for arm, future in futures.items():
                    row[arm] = future.result()
                    print(
                        f"第 {iteration} 轮 {task.name} {arm} 已交付，库条目 {len(row[arm]['after'])}",
                        flush=True,
                    )
            for arm, data in row.items():
                if isinstance(provider, Flash):
                    data["usage"] = provider.budget.totals(prefix + "/" + arm + "/")
                    if arm == "base" and references is not None:
                        data["usage"] = saved["usage"]
                        data["replayed"] = True
                    if data["usage"]["unsettled"]:
                        raise RuntimeError("有未确认的模型费用")
            results.append({"iteration": iteration, "task": task.name, "results": row})
            save(home / "sealed.json", results[-1])
            if isinstance(provider, Flash):
                print("累计用量", provider.budget.totals(), flush=True)
    save(folder / "sealed.json", {"plan": digest(plan), "results": results})
    return results


def main():
    p = argparse.ArgumentParser(
        description="先运行 ./gradlew :cli:installDist。仅显式启用 --live 才会付费调用模型。"
    )
    p.add_argument(
        "--live", action="store_true", required=True, help="将公开夹具和执行证据发送给 DeepSeek Flash"
    )
    p.add_argument("--ledger", required=True, type=Path)
    p.add_argument("--budget-usd", required=True, type=Decimal)
    p.add_argument("--out", required=True, type=Path)
    p.add_argument("--references", type=Path, help="复用完全配对的 k=1 参考执行，库重新从空开始")
    p.add_argument("--env-file", type=Path)
    p.add_argument("--upstream", action="store_true", help="使用 PYTHONPATH 中固定版本的 Harness²")
    p.add_argument("--repeat", action="store_true", help="增加相同执行次数的 H₀ 盲选对照")
    p.add_argument("--full-only", action="store_true", help="只运行公共参考和带经验库的改进组")
    p.add_argument("--mode", choices=("parallel", "sequential"), default="parallel")
    p.add_argument("--k", type=int, default=1)
    p.add_argument("--rounds", type=int, default=1)
    p.add_argument("--workers", type=int, choices=(1, 2, 3, 4), default=2)
    inputs = p.add_mutually_exclusive_group()
    inputs.add_argument("--cases", nargs="+", choices=CASES, default=ORDERS)
    inputs.add_argument(
        "--tasks", type=Path, help="将指定 JSON 中的任务和源码发给模型，执行完整改进流程，不评分"
    )
    args = p.parse_args()
    if len(set(args.cases)) != len(args.cases):
        p.error("同一轮任务不能重复")
    os.umask(0o077)
    arms = (
        (["upstream"] if args.upstream else []) + ["full", "empty"] + (["repeat"] if args.repeat else [])
    )
    if args.full_only and (args.repeat or args.upstream):
        p.error("--full-only 不与 --upstream 或 --repeat 同用")
    if args.tasks or args.full_only:
        arms.remove("empty")
    tasks = input_stream(args.tasks) if args.tasks else [fixture(n) for n in args.cases]
    meter = Budget(args.ledger, args.budget_usd)
    try:
        suite(
            args.out,
            Flash(credential(args.env_file), meter),
            tasks,
            arms,
            k=args.k,
            mode=args.mode,
            rounds=args.rounds,
            workers=args.workers,
            references=args.references,
            custom=args.tasks is not None,
        )
    finally:
        print("累计用量", meter.totals(), flush=True)


if __name__ == "__main__":
    main()
