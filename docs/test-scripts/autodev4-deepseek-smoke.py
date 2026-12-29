#!/usr/bin/env python3
"""Exercise the installed CLI with DeepSeek Flash and SQLite across JVM processes."""
import json
import os
from pathlib import Path
import secrets
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[2]
CLI = ROOT / "autodev4/cli/build/install/autodev3/bin/autodev3"


def main():
    key = os.environ.get("DEEPSEEK_API_KEY")
    if not key:
        result = subprocess.run(
            ["security", "find-generic-password", "-s", "AutoDev4 DeepSeek API Key",
             "-a", os.environ["USER"], "-w"],
            capture_output=True, text=True, check=True,
        )
        key = result.stdout.strip()
    if not key:
        raise RuntimeError("DeepSeek credential is empty")
    env = {name: value for name, value in os.environ.items()
           if not name.startswith(("AUTODEV3_", "DEEPSEEK_"))}
    env.update(AUTODEV3_API="openai-completions", AUTODEV3_MODEL="deepseek-flash",
               AUTODEV3_BASE_URL="https://api.deepseek.com", DEEPSEEK_API_KEY=key)
    with tempfile.TemporaryDirectory(prefix="autodev4-runtime-flash-") as directory:
        root = Path(directory)
        workspace = root / "workspace"
        workspace.mkdir()
        marker = secrets.token_hex(12)
        (workspace / "input.txt").write_text(marker + "\n")
        args = [str(CLI), "--workspace", str(workspace), "--state-dir", str(root / "state"),
                "--store", "sqlite", "--session", "architecture-smoke", "--json"]

        def prompt(text, capabilities=()):
            result = subprocess.run([*args, *capabilities, "--", text], env=env,
                                    capture_output=True, text=True, timeout=180)
            assert key not in result.stdout + result.stderr, "Credential appeared in output"
            if result.returncode:
                raise RuntimeError("CLI exited with status " + str(result.returncode))
            events = [json.loads(line) for line in result.stdout.splitlines() if line.strip()]
            assert events and events[-1]["type"] == "agent_end"
            tools = [event for event in events if event["type"] == "tool_execution_end"]
            assert all(not event.get("isError") for event in tools), "Tool execution failed"
            return tools, json.dumps(events)

        tools, _ = prompt(
            "Complete these actions with real tool calls. Read input.txt, then write its exact "
            "contents to output.txt. Execute bash command `printf shell-ok > shell.txt`. "
            "Then give a short completion message. Do not change input.txt.",
            ["--allow-write", "--allow-shell"],
        )
        names = {event["toolName"] for event in tools}
        assert {"read", "write", "bash"} <= names, names
        assert (workspace / "output.txt").read_text().strip() == marker
        assert (workspace / "shell.txt").read_text() == "shell-ok"
        first = (workspace / "output.txt").stat().st_mtime_ns
        tools, transcript = prompt(
            "This is a new JVM reopening our existing SQLite session in read-only mode. "
            "Read output.txt and shell.txt using tools, report both exact contents, "
            "and mention which input file you copied in our previous turn. Do not modify files.",
        )
        assert "read" in {event["toolName"] for event in tools}
        assert not ({"write", "edit", "bash"} & {event["toolName"] for event in tools})
        assert marker in transcript and "shell-ok" in transcript and "input.txt" in transcript
        assert (workspace / "output.txt").stat().st_mtime_ns == first
        for file in (root / "state").rglob("*"):
            if file.is_file():
                assert key.encode() not in file.read_bytes(), "Credential appeared in state"
    print(json.dumps({"model": "deepseek-flash", "firstProcess": "read/write/bash passed",
                      "secondProcess": "SQLite resume and read-only reopen passed",
                      "credentialLeakCheck": "passed"}))


if __name__ == "__main__":
    main()
