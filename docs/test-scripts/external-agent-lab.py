"""Local-only integration lab with real CLI processes and a deterministic Responses peer."""

import base64
import hashlib
import json
import os
import re
import secrets
import shutil
import signal
import socket
import sqlite3
import subprocess
import tempfile
import threading
import time
import urllib.parse as url
import urllib.request as http
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path


class Responses(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_GET(self):
        self.send_error(404)

    def do_POST(self):
        body = self.rfile.read(int(self.headers.get("Content-Length", 0)))
        if not self.path.endswith("/responses"):
            self.send_error(404)
            return
        print("Responses fixture", self.path, len(body), flush=True)
        if (root / "hold").exists():
            (root / "started").touch()
            for _ in range(300):
                if not (root / "hold").exists():
                    break
                time.sleep(0.1)
            return
        markers = re.findall(rb"lab-[a-f0-9]{16}", body)
        answer = "isolated response"
        if markers:
            # A provider may issue auxiliary requests after the assistant response.
            # Count only actual user turns; the native history is checked separately.
            items = json.loads(body)["input"]
            if items and items[-1].get("role") == "user":
                traces.append([m.decode() for m in markers])
            answer = "seen " + markers[-1].decode()
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        msg_id = "msg_" + secrets.token_hex(12)
        resp_id = "resp_" + secrets.token_hex(12)
        msg = {
            "id": msg_id,
            "type": "message",
            "status": "completed",
            "role": "assistant",
            "content": [{"type": "output_text", "text": answer, "annotations": []}],
        }
        for kind, data in [
            (
                "response.created",
                {
                    "response": {
                        "id": resp_id,
                        "status": "in_progress",
                        "output": [],
                    }
                },
            ),
            (
                "response.output_item.added",
                {
                    "output_index": 0,
                    "item": {**msg, "status": "in_progress", "content": []},
                },
            ),
            (
                "response.output_text.delta",
                {
                    "output_index": 0,
                    "content_index": 0,
                    "item_id": msg_id,
                    "delta": answer,
                },
            ),
            ("response.output_item.done", {"output_index": 0, "item": msg}),
            (
                "response.completed",
                {
                    "response": {
                        "id": resp_id,
                        "status": "completed",
                        "output": [msg],
                        "usage": {
                            "input_tokens": 10,
                            "output_tokens": 4,
                            "total_tokens": 14,
                        },
                    }
                },
            ),
        ]:
            self.wfile.write(
                (
                    "event: "
                    + kind
                    + "\ndata: "
                    + json.dumps(dict(type=kind, **data))
                    + "\n\n"
                ).encode()
            )
            self.wfile.flush()


def post(path, data, form=False):
    content = url.urlencode(data).encode() if form else json.dumps(data).encode()
    headers = {
        "Content-Type": "application/x-www-form-urlencoded"
        if form
        else "application/json"
    }
    try:
        with http.urlopen(http.Request(base + path, content, headers), timeout=10) as r:
            return json.load(r)
    except http.HTTPError as e:
        print(path, e.code, json.load(e).get("message", "request refused"))
        raise


def authorize():
    pairing = json.loads(
        subprocess.check_output(
            [t3, "auth", "pairing", "create", "--json", "--base-dir", str(root / "t3")],
            env=env,
            cwd=project,
        )
    )
    redirect = "http://127.0.0.1:51234/callback"
    reg = post(
        "/oauth/mcp/register",
        {
            "client_name": "AutoDev isolated test",
            "redirect_uris": [redirect],
            "grant_types": ["authorization_code"],
            "response_types": ["code"],
            "token_endpoint_auth_method": "none",
        },
    )
    verifier = secrets.token_urlsafe(48)
    challenge = (
        base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest())
        .decode()
        .rstrip("=")
    )
    request = {
        "client_id": reg["client_id"],
        "redirect_uri": redirect,
        "response_type": "code",
        "resource": base + "/mcp",
        "code_challenge_method": "S256",
        "code_challenge": challenge,
        "state": secrets.token_urlsafe(24),
    }
    decision = post(
        "/oauth/mcp/decision",
        {
            "authorization": request,
            "decision": {
                "_tag": "pairing-code",
                "access": "approval-required",
                "code": pairing.get("token") or pairing.get("credential"),
            },
        },
    )
    reply = url.parse_qs(url.urlparse(decision["redirectTo"]).query)
    assert reply["state"] == [request["state"]] and reply["iss"] == [base]
    token = post(
        "/oauth/mcp/token",
        {
            "grant_type": "authorization_code",
            "client_id": reg["client_id"],
            "redirect_uri": redirect,
            "code": reply["code"][0],
            "code_verifier": verifier,
            "resource": base + "/mcp",
        },
        True,
    )
    (root / "token").write_text(token["access_token"])


def audit():
    ids = set()
    for name in ["local", "direct", "t3-codex"]:
        for db in (root / name).rglob("state_*.sqlite"):
            with sqlite3.connect(db.as_uri() + "?mode=ro", uri=True) as con:
                rows = con.execute("select id,memory_mode from threads").fetchall()
                assert all(mode == "disabled" for _, mode in rows), name
                ids.update(i for i, _ in rows)
                print(name, "isolated rows", len(rows), "memory enabled: 0")
    for db in (Path.home() / ".codex").glob("state_*.sqlite"):
        with sqlite3.connect(db.as_uri() + "?mode=ro", uri=True) as con:
            for i in ids:
                assert not con.execute(
                    "select 1 from threads where id=?", (i,)
                ).fetchone()
            assert not con.execute(
                "select 1 from threads where cwd=?", (str(project),)
            ).fetchone()
    print("personal test rows: 0", flush=True)
    return ids


def seed_codex():
    home = str(root / "direct")
    result = subprocess.run(
        [
            codex,
            "exec",
            "--json",
            "--sandbox",
            "read-only",
            "--no-subagents",
            "--skip-git-repo-check",
            "-c",
            "memories.generate_memories=false",
            "-c",
            "memories.use_memories=false",
            "-",
        ],
        env={
            "HOME": home,
            "CODEX_HOME": home,
            "CODEX_SQLITE_HOME": home,
            "PATH": env["PATH"],
            "LANG": env["LANG"],
        },
        cwd=project,
        input="Read-only protocol test",
        capture_output=True,
        text=True,
        timeout=45,
        check=True,
    )
    thread = json.loads(result.stdout.splitlines()[0])["thread_id"]
    assert thread in audit()
    return thread


def conversation(driver):
    config = {
        "STATE": str(root),
        "REVISION": "lab",
    }
    if driver == "codex":
        thread = seed_codex()
        config.update(
            WORKSPACE=str(project), CODEX_BIN=codex, CODEX_HOME=str(root / "direct")
        )
    else:
        config.update(
            T3_URL=base + "/mcp",
            T3_TOKEN=(root / "token").read_text(),
            T3_PROJECT=(root / "project-id").read_text(),
            T3_MODEL=(root / "model").read_text(),
            T3_PROVIDER="codex",
        )
    command_env = {
        "PATH": env["PATH"],
        "LANG": env["LANG"],
        "HOME": str(root / "home"),
        **{"AUTODEV_EXTERNAL_" + k: v for k, v in config.items()},
    }
    if "JAVA_HOME" in os.environ:
        command_env["JAVA_HOME"] = os.environ["JAVA_HOME"]

    command = ["cli/build/install/autodev3/bin/autodev3", "external", driver]

    def run(*args, prompt=""):
        proc = subprocess.run(
            [*command, *args],
            check=False,
            env=command_env,
            input=prompt,
            text=True,
            capture_output=True,
            timeout=60,
        )
        if proc.returncode:
            raise RuntimeError(
                (driver, args[0], proc.stderr[-300:], proc.stdout[-250:])
            )
        return json.loads(proc.stdout.splitlines()[-1])

    threads = run("list")["threads"]
    if driver == "t3":
        [thread] = [t["id"] for t in threads if t["title"] == "Read-only protocol test"]
    assert thread in [t["id"] for t in threads], threads
    opened = run("open", thread)
    assert any(
        m["text"] == "isolated response" for m in opened["history"]["messages"]
    ), opened
    chat = opened["ref"]["id"]
    markers = ["lab-" + secrets.token_hex(8) for _ in range(2)]
    refs = []
    for i, prompt in enumerate(markers):
        result = run("send", chat, str(i), prompt=prompt)
        assert (
            result["state"] == "COMPLETED" and result["answer"] == "seen " + prompt
        ), result
        assert run("open", thread)["ref"]["id"] == chat
        assert run("send", chat, str(i), prompt=prompt) == result
        refs.append(result["ref"]["id"])
        audit()
    assert refs[0] != refs[1]
    assert run("status", chat, refs[0])["answer"] == "seen " + markers[0]
    history = run("history", chat)
    assert history["thread"]["id"] == thread
    messages = [m["text"] for m in history["messages"]]
    assert messages[-4:] == [x for m in markers for x in (m, "seen " + m)], messages
    assert any(markers[0] in t and markers[1] in t for t in traces), traces
    for marker in markers:
        assert messages.count(marker) == 1
        assert messages.count("seen " + marker) == 1
        assert sum(t[-1] == marker and t.count(marker) == 1 for t in traces) == 1, (
            traces
        )
    command_env["AUTODEV_EXTERNAL_LIMIT"] = "1"
    page = run("history", chat)
    earlier = run("history", chat, page["earlier"])
    assert [m["text"] for m in earlier["messages"] + page["messages"]] == messages[
        -(4 if driver == "codex" else 2) :
    ]
    del command_env["AUTODEV_EXTERNAL_LIMIT"]
    print(
        driver,
        "reopened native thread, two follow-ups, prior context and history paging verified",
    )
    (root / "hold").touch()
    try:
        with subprocess.Popen(
            [*command, "send", chat, "stop"],
            env=command_env,
            stdin=subprocess.PIPE,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        ) as sender:
            sender.stdin.write("Test interruption on existing thread")
            sender.stdin.close()
            for _ in range(200):
                if (root / "started").exists() or sender.poll() is not None:
                    break
                time.sleep(0.1)
            assert (root / "started").exists()
            ref = json.loads(sender.stdout.readline())
            run("cancel", chat, ref["id"])
            sender.wait(timeout=25)
            view = json.loads(sender.stdout.readline())
            assert (
                view["state"] == "CANCELLED" and view["cancellation"] == "CONFIRMED"
            ), view
    finally:
        (root / "hold").unlink(missing_ok=True)
        (root / "started").unlink(missing_ok=True)
    assert run("open", thread)["ref"]["id"] == chat
    assert run("status", chat, refs[1])["answer"] == "seen " + markers[1]
    print(driver, "cancelled exact follow-up from second CLI; prior result intact")


if __name__ == "__main__":
    traces = []
    os.umask(0o077)
    root = Path(tempfile.mkdtemp(prefix="autodev-agents-")).resolve()
    print(root, flush=True)
    server = ThreadingHTTPServer(("127.0.0.1", 0), Responses)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    for name in ["local", "direct", "t3-codex", "t3", "project", "receipts", "home"]:
        (root / name).mkdir()
    project = root / "project"
    subprocess.run(["git", "init", "-q", project], check=True)
    for name in ["local", "direct", "t3-codex"]:
        (root / name / "config.toml").write_text(f"""model_provider = "fixture"
model = "gpt-5.4"
[model_providers.fixture]
name = "Local test fixture"
base_url = "http://127.0.0.1:{server.server_port}/v1"
wire_api = "responses"
requires_openai_auth = false
[memories]
generate_memories = false
use_memories = false
""")
    t3, codex = shutil.which("t3"), shutil.which("codex")
    if not t3 or not codex:
        raise SystemExit("Both t3 and codex must be on PATH")
    env = {
        "PATH": f"{Path(codex).parent}:/opt/homebrew/bin:/usr/bin:/bin:/usr/sbin:/sbin",
        "HOME": str(root / "home"),
        "T3CODE_HOME": str(root / "t3"),
        "CODEX_HOME": str(root / "t3-codex"),
        "CODEX_SQLITE_HOME": str(root / "t3-codex"),
        "LANG": "en_US.UTF-8",
    }
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    base = f"http://127.0.0.1:{port}"
    (root / "url").write_text(base + "/mcp")
    (root / "binary").write_text(codex)
    proc = subprocess.Popen(
        [
            t3,
            "--host",
            "127.0.0.1",
            "--port",
            str(port),
            "--no-browser",
            "--auto-bootstrap-project-from-cwd",
            str(project),
        ],
        cwd=project,
        env=env,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.STDOUT,
        start_new_session=True,
    )
    try:
        for _ in range(100):
            try:
                with http.urlopen(
                    base + "/.well-known/oauth-authorization-server", timeout=1
                ):
                    break
            except OSError:
                time.sleep(0.2)
        else:
            raise RuntimeError("Isolated T3 server did not start")
        authorize()
        audit()
        test_env = {k: v for k, v in os.environ.items() if not k.startswith("CODEX_")}
        test_env["AUTODEV_ISOLATED_AGENT_LAB"] = str(root)
        for test in ["isolatedCodex", "isolatedT3"]:
            subprocess.run(
                [
                    "./gradlew",
                    ":host:jvmTest",
                    "--rerun",
                    "--tests",
                    "*ExternalAgentLiveTest." + test,
                    "--console=plain",
                ],
                env=test_env,
                check=True,
                timeout=180,
            )
            audit()
        subprocess.run(
            ["./gradlew", ":cli:installDist", "--console=plain"],
            env=test_env,
            check=True,
        )
        for driver in ["codex", "t3"]:
            conversation(driver)
        # Check native executions independently of cached results.
        local = list((root / "receipts").glob("*/receipt.json"))
        assert sorted(json.loads(p.read_text())["state"] for p in local) == [
            "CANCELLED",
            "COMPLETED",
        ]
        database = root / "t3/userdata/statev2.sqlite"
        with sqlite3.connect(database.as_uri() + "?mode=ro", uri=True) as con:
            runs = con.execute(
                "select status from orchestration_v2_projection_runs order by status"
            ).fetchall()
            assert runs == [("completed",)] * 3 + [("interrupted",)] * 2, runs
        print("Both providers: delegation, cancellation and continuation verified.")
    finally:
        if proc.poll() is None:
            os.killpg(proc.pid, signal.SIGTERM)
        proc.wait(timeout=12)
        (root / "token").unlink(missing_ok=True)
        try:
            audit()
        finally:
            server.shutdown()
            shutil.rmtree(root)
