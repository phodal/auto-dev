"""AutoDev substrate. The only task inputs are a user request and a public source tree."""

import difflib
import hashlib
import json
import os
import shutil
import subprocess
import tempfile
import time
from dataclasses import dataclass
from pathlib import Path, PurePosixPath

from evolution import Record
from provider import MODEL, TurnLimit, endpoint

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
CLI = ROOT / "cli/build/install/autodev3/bin/autodev3"


def encode(data):
    return json.dumps(data, sort_keys=True, ensure_ascii=False, allow_nan=False)


def digest(data):
    return hashlib.sha256(encode(data).encode()).hexdigest()


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2, allow_nan=False) + "\n")


def read_tree(root):
    files = {}
    if root.is_symlink() or not root.is_dir():
        raise ValueError("需要真实目录")
    for file in sorted(root.rglob("*")):
        if file.is_symlink() or not (file.is_dir() or file.is_file()):
            raise ValueError("不允许符号链接或特殊文件")
        if file.is_file():
            if file.stat().st_size > 512_000 or len(files) >= 128:
                raise ValueError("实验文件过多或过大")
            files[file.relative_to(root).as_posix()] = file.read_bytes().decode()
    return files


def write_tree(root, tree):
    root.mkdir(parents=True)
    for name, data in tree.items():
        rel = PurePosixPath(name)
        if (
            not rel.parts
            or rel.is_absolute()
            or ".." in rel.parts
            or "\\" in name
            or name != str(rel)
            or not isinstance(data, str)
        ):
            raise ValueError("配置树包含非法路径或内容")
        file = root / rel
        file.parent.mkdir(parents=True, exist_ok=True)
        with file.open("xb") as out:
            out.write(data.encode())


def materialise(root, tree):
    """Only the host can extend the exported skill index, never the editor."""
    tree = dict(tree)
    manifest = json.loads(tree["manifest.json"])
    added = {p.split("/")[1] for p in tree if p.startswith("skills/")} - set(manifest["skills"])
    if added:
        manifest["skills"].extend(sorted(added))
        tree["manifest.json"] = json.dumps(manifest, ensure_ascii=False, indent=4) + "\n"
    write_tree(root, tree)
    for name in ("skills", "tools"):
        (root / name).mkdir(exist_ok=True)
    return tree


@dataclass(frozen=True)
class Task:
    name: str
    prompt: str
    source: dict[str, str]
    domain: str = "coding"

    @property
    def identity(self):
        return digest([self.name, self.prompt, self.source])

    @property
    def turn_limit(self):
        return 24 if self.domain == "context-engine" else 14


def environment():
    # No provider credentials, JVM flags or personal session variables in the child.
    return {k: os.environ[k] for k in ("PATH", "JAVA_HOME", "LANG", "TMPDIR") if k in os.environ}


def export(folder, source):
    workspace, baseline = folder / "workspace", folder / "base"
    write_tree(workspace, source)
    subprocess.run(
        [CLI, "harness", "export", "--allow-write", "--workspace", workspace, "--output", baseline],
        cwd=workspace,
        env=environment(),
        timeout=45,
        check=True,
        stdout=subprocess.PIPE,
    )
    return read_tree(baseline)


def diff(before, after):
    changes = []
    for name in sorted(before.keys() | after.keys()):
        if before.get(name) != after.get(name):
            changes.extend(
                difflib.unified_diff(
                    before.get(name, "").splitlines(),
                    after.get(name, "").splitlines(),
                    "a/" + name,
                    "b/" + name,
                    lineterm="",
                )
            )
    return "\n".join(changes)


def text(message):
    return "".join(p["text"] for p in message["content"] if p.get("type") == "text")


def project(events, exhausted=False):
    """Render actions and observations without copying hidden thinking or streaming duplicates."""
    if not events or events[-1]["type"] != "agent_end":
        raise RuntimeError("执行未正常结束")
    lines, calls, pending = [], [], {}
    answer = None
    for event in events:
        kind = event["type"]
        if kind == "message_end" and event["message"]["role"] == "assistant":
            answer = event["message"]
            if answer["model"] != MODEL:
                raise RuntimeError("模型标识变化")
            if text(answer):
                lines.append("[ASSISTANT] " + encode(text(answer)))
        if kind == "tool_execution_start":
            call_id, name = event["toolCallId"], event["toolName"]
            if name not in {"read", "ls", "find", "grep", "edit", "write"} or call_id in pending:
                raise RuntimeError("工具权限或调用序列不符")
            calls.append(name)
            pending[call_id] = len(calls)
            lines.append(f"[ACTION] {len(calls)} {name} " + encode(event["args"]))
        if kind == "tool_execution_end":
            call_id = event["toolCallId"]
            number = pending.pop(call_id)
            status = "ERROR" if event["isError"] else "OBSERVATION"
            lines.append(f"[{status}] {number} " + encode(event["result"]))
    if pending or answer is None:
        raise RuntimeError("工具调用未闭合或没有最终事件")
    if exhausted:
        lines.append("[ERROR] 已达到本次模型调用次数上限，未完成交付")
        return "\n".join(lines), "", calls
    if answer["stopReason"] == "length":
        lines.append("[ERROR] 模型达到本次输出长度限制，未完成交付")
        return "\n".join(lines), "", calls
    if answer["stopReason"] != "stop":
        raise RuntimeError("模型执行出错，未完成交付")
    return "\n".join(lines), text(answer), calls


class Executor:
    """One fresh working tree, CLI process, session and receipt store per execution."""

    def __init__(self, folder, task, provider, prefix):
        self.folder, self.task, self.provider, self.prefix = folder, task, provider, prefix

    def __call__(self, label, tree):
        out = self.folder / label
        out.mkdir(parents=True)
        # Keep the arm, stage, source project and judge locations out of the solver's cwd.
        with tempfile.TemporaryDirectory(prefix="autodev-") as tmp:
            workspace = Path(tmp).resolve() / "workspace"
            return self._run(label, out, workspace, tree)

    def _run(self, label, out, workspace, tree):
        mounted = out / "harness"
        write_tree(workspace, self.task.source)
        installed = materialise(mounted, tree)
        requests = []

        def send(body):
            if any(
                t["function"]["name"] not in ("read", "find", "ls", "grep", "edit", "write")
                for t in body.get("tools", [])
            ):
                raise RuntimeError("实际工具列表超出范围")
            # Only the initial model input is used for the paired baseline check.
            canonical = encode(body).replace(str(workspace), "<workspace>")
            requests.append(hashlib.sha256(canonical.encode()).hexdigest())
            return self.provider.executor(self.prefix + "/" + label, body)

        started = time.monotonic()
        turns = self.task.turn_limit
        exhausted = False
        try:
            with endpoint(send, max_turns=turns) as env:
                process = self._launch(out, workspace, mounted, env)
        except TurnLimit:
            # The endpoint raises only after the CLI has closed its event stream.
            exhausted = True
        (out / "events.jsonl").write_bytes(process.stdout)
        if process.returncode not in (0, 1) or not process.stdout:
            (out / "cli.err").write_bytes(process.stderr)
            raise RuntimeError(f"执行器退出 {process.returncode}，详见 {out / 'cli.err'}")
        events = [json.loads(line) for line in process.stdout.splitlines()]
        trace, final, tools = project(events, exhausted)
        output = read_tree(workspace)
        shutil.move(workspace, out / "workspace")
        patch = diff(self.task.source, output)
        delivered = bool(final.strip() and patch)
        view = Record(
            trace.replace(str(workspace), "<workspace>"),
            (final.replace(str(workspace), "<workspace>") + "\n\n" + patch).strip() if delivered else "",
        )
        (out / "trajectory.txt").write_text(view.trajectory)
        (out / "deliverable.txt").write_text(view.deliverable)
        save(
            out / "run.json",
            {
                "input": self.task.identity,
                "harness": digest(installed),
                "output": digest(output),
                "requests": requests,
                "tools": tools,
                "delivered": delivered,
                "turn_limit": turns,
                "seconds": round(time.monotonic() - started, 3),
                "changes": sorted(
                    k
                    for k in output.keys() | self.task.source.keys()
                    if output.get(k) != self.task.source.get(k)
                ),
            },
        )
        return view

    def _launch(self, out, workspace, mounted, env):
        return subprocess.run(
            [
                CLI,
                "--workspace",
                workspace,
                "--state-dir",
                out / "state",
                "--harness-dir",
                mounted,
                "--harness-snapshot",
                out / "effective.json",
                "--session",
                "trial",
                "--allow-write",
                "--json",
                "--",
                "-",
            ],
            cwd=workspace,
            check=False,
            env=environment() | env,
            input=self.task.prompt.encode(),
            capture_output=True,
            timeout=420,
        )
