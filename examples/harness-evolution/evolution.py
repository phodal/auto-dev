"""Pure Harness^2 task-flow core. Hosts inject execute/improve; no I/O or scoring."""

from __future__ import annotations

import json
import random
import re
from copy import deepcopy
from dataclasses import asdict, dataclass, field
from typing import Any

Tree = dict[str, str]
_FIXED = frozenset({"manifest.json", "preamble.md", "addendum.md", "guardrails.md", "memory.md"})
_TOOL = re.compile(r"^tools/([a-z0-9]+(?:-[a-z0-9]+)*)\.md$")
_SKILL = re.compile(r"^skills/([a-z0-9]+(?:-[a-z0-9]+)*)/SKILL\.md$")
_EVIDENCE = re.compile(r"([a-z]+[0-9]+):([LD])([1-9][0-9]{0,7})")
_UUID = re.compile(r"\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b")
_MAX_K, _MAX_BYTES = 5, 65536


@dataclass
class Record:
    trajectory: str
    deliverable: str


@dataclass
class Entry:
    task_id: str
    harness: Tree
    cue: str
    lesson: str
    evidence: list[str]


@dataclass
class Result:
    records: dict[str, Record]
    trees: dict[str, Tree]
    chosen: str
    entry: Entry | None
    decisions: dict[str, Any] = field(default_factory=dict)


class Reject(ValueError):
    """Format or validation failure that may be retried once."""


def run_task(
    task_id: str,
    task: str,
    base: Tree,
    library: list[Entry],
    execute,
    improve,
    *,
    k: int = 1,
    mode: str = "parallel",
    adopt=None,
) -> Result:
    """All inputs are copied before crossing a callback boundary. Only the caller persists R."""
    if type(k) is not int or not 1 <= k <= _MAX_K or mode not in {"parallel", "sequential"}:
        raise ValueError("k 必须是 1 到 5 的整数，模式为 parallel 或 sequential")
    base = _freeze_tree(base)
    common = {"task": task, "library": [asdict(entry) for entry in library]}
    records, trees = {}, {}
    decisions = {"stages": {}, "retries": [], "fallbacks": []}

    def roll(label, tree):
        trees[label] = dict(tree)
        record = execute(label, dict(tree))
        if not isinstance(record, Record):
            raise TypeError("execute 必须返回 Record")
        records[label] = deepcopy(record)

    def edit(label, current, visible, references, candidates=None, history=None):
        ctx = dict(common, harness=current, records={key: asdict(rec) for key, rec in visible.items()})
        if candidates:
            ctx["candidates"] = candidates
        if history:
            ctx["prior"] = history

        def parse(reply):
            return _parse_edit(reply, visible, current, references, candidates)

        reply = _ask(label, ctx, improve, decisions, parse)
        if reply is None:
            decisions["fallbacks"].append(label)
            reply = {
                "patch": {},
                "reason": decisions["retries"][-1]["reason"],
                "evidence": [],
                "fallback": True,
            }
        decisions["stages"][label] = reply
        return reply

    for i in range(1, k + 1):
        roll(f"base{i}", base)
    bases = dict(records)
    wide = mode == "parallel"
    current, history, finals = base, None, []
    for step in range(1, 2 if wide else k + 1):
        indexes = range(1, k + 1) if wide else (step,)
        references = list(bases) if step == 1 else [finals[-1]]
        # No proposal can see its siblings. Do not start probing until the set is complete.
        candidates = {}
        for role in ("inv", "dom"):
            for index in indexes:
                label = f"{role}{index}"
                candidates[label] = edit(label, current, records, references, history=history)
        for label, proposal in candidates.items():
            roll(label, current | proposal["patch"])
        pool = dict(records)
        for index in indexes:
            label = f"agg{index}" if wide else f"c{index}"
            proposal = edit(label, current, pool, references, candidates, history)
            roll(label, current | proposal["patch"])
            finals.append(label)
        if not wide:
            current = trees[finals[-1]]
            history = {"label": finals[-1], "decisions": deepcopy(decisions["stages"])}

    chosen = blind_choice(task_id, task, {label: records[label] for label in finals}, improve, decisions)
    if adopt is not None:
        # The caller seals the selected files before reflection can see them.
        adopt(chosen)
    if not records[chosen].deliverable.strip():
        decisions["missing_deliverable"] = True
        decisions["reflect"] = {"status": "NO_ENTRY", "reason": "未完成交付，跳过反思"}
        return Result(records, trees, chosen, None, decisions)
    ctx = dict(
        common,
        chosen=chosen,
        harness=trees[chosen],
        initial=base,
        records={label: asdict(rec) for label, rec in records.items()},
        candidates=decisions["stages"],
        selection=decisions["selection"],
    )
    reflection = _ask("reflect", ctx, improve, decisions, lambda raw: _parse_reflect(raw, records))
    reason = _entry_block(reflection, chosen, records, trees)
    decisions["reflect"] = {"status": "NO_ENTRY" if reason else "ENTRY", "reason": reason}
    entry = None if reason else Entry(task_id, dict(trees[chosen]), **reflection)
    return Result(records, trees, chosen, entry, decisions)


def _ask(stage, ctx, improve, decisions, parse):
    last = ""
    for attempt in (1, 2):
        payload = deepcopy(ctx)
        if stage != "select":
            payload["attempt"] = attempt
            if last:
                payload["rejection"] = last
        raw = improve(stage, payload)  # Billing/timeout/permission errors propagate.
        try:
            return parse(raw)
        except Reject as exc:
            last = str(exc)
            decisions["retries"].append({"stage": stage, "reason": last})
    return None


def _parse_edit(raw, visible, start, refs, cands):
    data = _keys(raw, {"patch", "reason", "evidence"})
    patch, reason, evidence = data["patch"], data["reason"], data["evidence"]
    if not isinstance(patch, dict) or not isinstance(reason, str):
        raise Reject("patch 或 reason 类型无效")
    validate_patch(patch, start)
    checked = _check_ev(evidence, visible)
    if patch:
        if not reason.strip() or not checked:
            raise Reject("非空编辑需要非空 reason 与有效证据")
        if cands:
            cited = {item.rsplit(":", 1)[0] for item in checked}
            changed = [name for name, info in (cands or {}).items() if (start | info["patch"]) != start]
            if (
                not any(label in cited for label in (refs or {}))
                or not changed
                or not any(name in cited for name in changed)
            ):
                raise Reject("合成非空改动必须引用参考执行和实际改动的候选")
    return {"patch": dict(patch), "reason": reason, "evidence": checked}


def blind_choice(task_id, task, records, improve, decisions):
    finals = list(records)
    if len(finals) == 1:
        decisions["selection"] = {"skipped": True, "chosen": finals[0]}
        return finals[0]
    pool = [label for label in finals if str(records[label].deliverable).strip()]
    if not pool:
        # Keep one failed trace as evidence. There is no selection or substitute delivery.
        decisions["selection"] = {"skipped": True, "chosen": None, "error": "没有可选择的交付结果"}
        return finals[0]
    mapping = _anon(task_id, pool)
    ctx = {
        "task": task,
        "deliverables": {alias: records[label].deliverable for alias, label in mapping.items()},
    }
    reply = _ask("select", ctx, improve, decisions, lambda raw: _parse_select(raw, mapping))
    if reply is None:
        decisions["selection"] = {"error": "选择失败", "anonymous": mapping}
        raise ValueError("选择失败")
    chosen = mapping[reply["choice"]]
    decisions["selection"] = {"anonymous": mapping, "choice": reply["choice"], "chosen": chosen}
    return chosen


def _parse_select(raw, mapping):
    data = _keys(raw, {"choice"})
    if not isinstance(data["choice"], str) or data["choice"] not in mapping:
        raise Reject("choice 必须是已提供且有交付的匿名编号")
    return data


def _parse_reflect(raw, records):
    if raw == {}:
        return {"empty": True}
    data = _keys(raw, {"cue", "lesson", "evidence"})
    if (
        not isinstance(data["cue"], str)
        or not isinstance(data["lesson"], str)
        or not data["cue"].strip()
        or not data["lesson"].strip()
    ):
        raise Reject("cue 与 lesson 必须是非空字符串")
    data["evidence"] = _check_ev(data["evidence"], records)
    if not data["evidence"]:
        raise Reject("反思证据不能为空")
    return data


def _entry_block(reply, chosen, records, trees):
    if not reply or reply.get("empty"):
        return "没有可迁移的经验"
    if not records[chosen].deliverable.strip():
        return "采纳结果缺少交付"
    cited = {item.split(":")[0] for item in reply["evidence"]}
    if chosen not in cited:
        return "反思未引用本次交付"
    if chosen.startswith("c"):
        step = int(chosen[1:])
        refs = [f"c{step - 1}"] if step > 1 else [r for r in records if r.startswith("base")]
        probes = [f"inv{step}", f"dom{step}"]
    else:
        refs = [r for r in records if r.startswith("base")]
        probes = [r for r in records if r.startswith(("inv", "dom"))]
    # A changed config alone is not evidence. Require a probe of a retained component
    # and distinct observed behavior in both the probe and the adopted run.
    for ref in cited.intersection(refs):
        retained = {p for p, v in trees[chosen].items() if trees[ref].get(p) != v}
        if not retained or _same(records[ref], records[chosen]):
            continue
        for probe in cited.intersection(probes):
            if any(trees[probe].get(p) != trees[ref].get(p) for p in retained) and not _same(
                records[ref], records[probe]
            ):
                return ""
    return "缺少与采纳组件相关的参考、探测和交付对照"


def _allowed(path: str) -> bool:
    return path in _FIXED or bool(_TOOL.fullmatch(path) or _SKILL.fullmatch(path))


def _freeze_tree(tree: Tree) -> Tree:
    if not isinstance(tree, dict):
        raise TypeError("base 必须是字典")
    out: Tree = {}
    for path, content in tree.items():
        _check_text(path, content, base=True)
        if not _allowed(path):
            raise ValueError(f"不允许的路径: {path}")
        out[path] = content
    return out


def _check_text(path: Any, content: Any, *, base: bool = False) -> None:
    err = ValueError if base else Reject
    if not isinstance(path, str) or not isinstance(content, str):
        raise err("路径和内容必须是字符串")
    if "\x00" in path or "\x00" in content or path.startswith("/") or ".." in path.split("/"):
        raise err("路径或内容非法")
    try:
        size = len(content.encode("utf-8"))
    except UnicodeEncodeError:
        raise err("文件内容无法编码为 UTF-8")
    if size > _MAX_BYTES:
        raise err("修改超过字节限制")


def validate_patch(patch: dict[str, Any], start: Tree) -> None:
    for path, content in patch.items():
        _check_text(path, content)
        if path == "manifest.json":
            raise Reject("manifest.json 只读")
        if path in start:
            if not _allowed(path):
                raise Reject(f"不能修改路径: {path}")
        elif not _SKILL.fullmatch(path):
            raise Reject(f"只能修改已有文件或新增安全技能路径: {path}")
        if path.endswith("/SKILL.md"):
            _check_skill(path, content)
    if sum(1 for p in start.keys() | patch.keys() if p.startswith("skills/")) > 64:
        raise Reject("技能数量超过上限")
    if sum(len(v.encode()) for v in (start | patch).values()) + 8192 > 4 * 1024 * 1024:
        raise Reject("配置树过大，请缩小改动")


def _check_skill(path: str, content: str) -> None:
    # Edits use a strict subset of the host's metadata grammar. Unedited skills pass through.
    name = path.split("/")[1]
    header, sep, body = content.removeprefix("---\n").partition("\n---\n")
    if not content.startswith("---\n") or not sep or not body.strip():
        raise Reject("技能缺少 YAML frontmatter")
    fields = {}
    for line in header.split("\n"):
        key, sep, value = line.partition(": ")
        if not sep or key not in {"name", "description"} or key in fields:
            raise Reject("技能头只允许各一行 name 和 description")
        value = value.strip()
        if value.startswith('"'):
            try:
                value = json.loads(value)
                value.encode()
            except (ValueError, AttributeError) as error:
                raise Reject("技能头中的双引号字符串无效") from error
        elif re.fullmatch(r"'(?:[^']|'')*'", value):
            value = value[1:-1].replace("''", "'")
        elif (
            re.search(r"^['&*!|>{\[]|:(?:\s|$)|(?:^|\s)#", value)
            or value.lower() in {"null", "true", "false", "~"}
            or re.fullmatch(r"[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?", value)
        ):
            raise Reject("技能头中的特殊字符需要用双引号包围")
        fields[key] = value
    if (
        len(name) > 64
        or fields.get("name") != name
        or not fields.get("description", "").strip()
        or len(fields["description"].encode("utf-16-le")) > 2048
    ):
        raise Reject("技能 frontmatter 的 name/description 无效或与目录不一致")


def _check_ev(evidence: Any, records: dict[str, Record]) -> list[str]:
    if not isinstance(evidence, list) or any(not isinstance(item, str) for item in evidence):
        raise Reject("evidence 必须是字符串列表")
    checked = []
    for item in evidence:
        match = _EVIDENCE.fullmatch(item)
        if not match:
            raise Reject(f"证据格式无效: {item}")
        label, kind, number = match.group(1), match.group(2), int(match.group(3))
        record = records.get(label)
        if record is None:
            raise Reject(f"证据不可见或不存在: {item}")
        lines = (record.trajectory if kind == "L" else record.deliverable).splitlines()
        if number > len(lines) or not lines[number - 1].strip():
            raise Reject(f"证据行号无效或为空行: {item}")
        checked.append(item)
    return checked


def _keys(raw: Any, keys: set[str]) -> dict[str, Any]:
    if not isinstance(raw, dict):
        raise Reject("回复必须是 JSON 对象")
    try:
        json.dumps(raw)
    except (TypeError, ValueError) as exc:
        raise Reject("回复必须可 JSON 序列化") from exc
    if set(raw) != keys:
        raise Reject("回复字段必须精确匹配")
    return raw


def _behavior(record: Record):
    # Wording alone and concurrent observation order should not qualify an entry.
    events = [_UUID.sub("", line) for line in record.trajectory.splitlines()]
    actions = tuple(line for line in events if line.startswith("[ACTION]"))
    if not actions:
        return tuple(events)
    errors = tuple(sorted(line for line in events if line.startswith("[ERROR]")))
    return actions, errors, record.deliverable.partition("\n--- a/")[2]


def _same(left: Record, right: Record) -> bool:
    return _behavior(left) == _behavior(right)


def _anon(task_id: str, labels: list[str]) -> dict[str, str]:
    order = labels.copy()
    random.Random(task_id).shuffle(order)
    return {chr(ord("A") + i): label for i, label in enumerate(order)}
