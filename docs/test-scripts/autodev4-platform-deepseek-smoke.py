#!/usr/bin/env python3
"""Launch a platform agent on DeepSeek Flash. Reads the key from the environment only."""
import json
import os
import signal
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PLATFORM = ROOT / "platform/build/install/autodev4-platform/bin/autodev4-platform"
MODEL = "deepseek-flash"
PORT = int(os.environ.get("AUTODEV4_PLATFORM_SMOKE_PORT", "18080"))
BASE = f"http://127.0.0.1:{PORT}"


def key_from_env():
    key = os.environ.get("DEEPSEEK_API_KEY", "").strip()
    if not key:
        raise SystemExit("DEEPSEEK_API_KEY is required for the live platform check")
    return key


def request(method, path, body=None, token=None, timeout=30):
    data = None if body is None else json.dumps(body).encode()
    headers = {"content-type": "application/json"}
    if token:
        headers["authorization"] = f"Bearer {token}"
    req = urllib.request.Request(BASE + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode()
            if not raw:
                return resp.status, {}
            try:
                return resp.status, json.loads(raw)
            except json.JSONDecodeError:
                return resp.status, {"text": raw}
    except urllib.error.HTTPError as failure:
        raw = failure.read().decode()
        try:
            parsed = json.loads(raw) if raw else {}
        except json.JSONDecodeError:
            parsed = {"error": raw}
        return failure.code, parsed


def wait_ready(proc, timeout=30):
    deadline = time.time() + timeout
    while time.time() < deadline:
        if proc.poll() is not None:
            raise RuntimeError("platform exited before becoming ready")
        try:
            status, _ = request("GET", "/healthz", timeout=2)
            if status == 200:
                return
        except Exception:
            time.sleep(0.2)
    raise RuntimeError("platform did not become ready")


def scan_for_key(root: Path, key: str):
    encoded = key.encode()
    for path in root.rglob("*"):
        if path.is_file() and encoded in path.read_bytes():
            raise RuntimeError(f"credential appeared in {path}")


def main():
    key = key_from_env()
    if not PLATFORM.exists():
        raise SystemExit("platform distribution is missing; run ./gradlew :platform:installDist")
    with tempfile.TemporaryDirectory(prefix="autodev4-platform-flash-") as directory:
        data_dir = Path(directory)
        log_path = data_dir / "platform.log"
        env = {name: value for name, value in os.environ.items() if name != "DEEPSEEK_API_KEY"}
        with log_path.open("w") as log:
            proc = subprocess.Popen(
                [str(PLATFORM), "--data-dir", str(data_dir / "data"), "--port", str(PORT)],
                stdout=log,
                stderr=subprocess.STDOUT,
                env=env,
            )
        try:
            wait_ready(proc)
            status, boot = request("POST", "/api/v1/bootstrap", {
                "email": "owner@example.com", "password": "password", "org_name": "acme",
            })
            if status != 200:
                raise RuntimeError(f"bootstrap failed: {status}")
            token, org, project = boot["token"], boot["org_id"], boot["project_id"]
            status, catalog = request("GET", "/api/v1/provider-catalog")
            if status != 200 or not any(item.get("name") == "deepseek" for item in catalog):
                raise RuntimeError("provider catalog is missing deepseek")
            status, secret = request("POST", f"/api/v1/orgs/{org}/secrets", {
                "name": "deepseek", "value": key,
            }, token)
            if status != 200 or key in json.dumps(secret):
                raise RuntimeError("secret create failed or echoed the credential")
            status, provider = request("POST", f"/api/v1/orgs/{org}/model-providers", {
                "name": "deepseek", "secret_id": secret["id"],
            }, token)
            if status != 200 or provider.get("base_url") != "https://api.deepseek.com":
                raise RuntimeError("deepseek provider was not created with the catalog endpoint")
            if key in json.dumps(provider):
                raise RuntimeError("provider response echoed the credential")
            status, _ = request("POST", f"/api/v1/orgs/{org}/projects/{project}/grants", {
                "kind": "provider", "resource_id": provider["id"],
            }, token)
            if status != 200:
                raise RuntimeError("provider grant failed")
            source = json.dumps({
                "instruction": "Reply with one short sentence. Do not call tools.",
                "model": {"provider_config": "deepseek", "name": MODEL},
                "tools": {"read": {"permission": {"mode": "always_deny"}}},
            })
            status, config = request("POST", f"/api/v1/orgs/{org}/projects/{project}/agent-configs", {
                "source": source, "source_format": "json",
            }, token)
            if status != 200:
                raise RuntimeError("agent config compile failed")
            prompt = "Reply with exactly: platform-deepseek-ok"
            status, agent = request("POST", f"/api/v1/orgs/{org}/projects/{project}/agents", {
                "config": config["id"], "message": prompt,
            }, token)
            if status != 200:
                raise RuntimeError(f"agent launch failed: {status} {agent}")
            agent_id = agent["id"]
            answer = ""
            deadline = time.time() + 120
            events = []
            while time.time() < deadline:
                status, events = request(
                    "GET", f"/api/v1/orgs/{org}/projects/{project}/agents/{agent_id}/events", token=token,
                )
                if status != 200:
                    raise RuntimeError("event listing failed")
                dumped = json.dumps(events)
                if key in dumped:
                    raise RuntimeError("credential appeared in events")
                for event in events:
                    if event.get("event_kind") == "assistant_message":
                        answer = (event.get("data") or {}).get("text") or ""
                        break
                if answer:
                    break
                time.sleep(0.5)
            log_text = log_path.read_text(errors="replace")
            if key in log_text:
                raise RuntimeError("credential appeared in platform logs")
            scan_for_key(data_dir / "data", key)
            if not answer:
                kinds = [event.get("event_kind") for event in events]
                raise RuntimeError(f"model did not reply; events={kinds}")
            print(json.dumps({
                "model": MODEL,
                "provider": "deepseek",
                "endpoint": "https://api.deepseek.com",
                "faux": False,
                "replied": True,
                "answerPreview": answer[:200],
                "credentialLeakCheck": "passed",
            }))
        finally:
            proc.send_signal(signal.SIGTERM)
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()
                proc.wait(timeout=5)


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:
        print(json.dumps({"model": MODEL, "replied": False, "error": str(failure)}), file=sys.stderr)
        raise
