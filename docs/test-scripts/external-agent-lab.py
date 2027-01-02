"""Local-only integration lab with real CLI processes and a deterministic Responses peer."""

import base64
import hashlib
import json
import os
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
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        msg = {
            "id": "msg_demo",
            "type": "message",
            "status": "completed",
            "role": "assistant",
            "content": [
                {"type": "output_text", "text": "isolated response", "annotations": []}
            ],
        }
        for kind, data in [
            (
                "response.created",
                {
                    "response": {
                        "id": "resp_demo",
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
                    "item_id": "msg_demo",
                    "delta": "isolated response",
                },
            ),
            ("response.output_item.done", {"output_index": 0, "item": msg}),
            (
                "response.completed",
                {
                    "response": {
                        "id": "resp_demo",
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
    for name in ["local", "t3-codex"]:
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


if __name__ == "__main__":
    os.umask(0o077)
    root = Path(tempfile.mkdtemp(prefix="autodev-agents-")).resolve()
    print(root, flush=True)
    server = ThreadingHTTPServer(("127.0.0.1", 0), Responses)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    for name in ["local", "t3-codex", "t3", "project", "receipts", "home"]:
        (root / name).mkdir()
    project = root / "project"
    subprocess.run(["git", "init", "-q", project], check=True)
    for name in ["local", "t3-codex"]:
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
        # Independent of the host's cached result, verify the two native executions.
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
            assert runs == [("completed",), ("interrupted",)], runs
        print("Both providers: one completed, one cancelled, zero duplicate runs.")
    finally:
        if proc.poll() is None:
            os.killpg(proc.pid, signal.SIGTERM)
        proc.wait(timeout=12)
        (root / "token").unlink(missing_ok=True)
        audit()
        server.shutdown()
        shutil.rmtree(root)
