"""DeepSeek Flash only. Account for every request before sending it, including retries."""

import http.client
import json
import os
import sqlite3
from contextlib import closing, contextmanager
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from secrets import compare_digest, token_hex
from threading import Thread

MODEL = "deepseek-flash"
NANO = 1_000_000_000
# Peak USD per token, in nanodollars. Reserve a cache miss for the entire context.
# https://api-docs.deepseek.com/quick_start/pricing
INPUT, OUTPUT, CACHE_HIT = 300, 1200, 6
MAX_INPUT, MAX_OUTPUT = 1_048_576, 6144
RESERVE = MAX_INPUT * INPUT + MAX_OUTPUT * OUTPUT


def peak_cost(usage):
    return usage["nanodollars"] - usage["cached"] * (INPUT - CACHE_HIT)


class TurnLimit(RuntimeError):
    """The process received no further paid turn. Its partial work remains inspectable."""


def credential(file: Path | None):
    if file is None:
        key = os.environ.get("DEEPSEEK_API_KEY")
    else:
        if file.is_symlink() or not file.is_file() or file.stat().st_size > 65536:
            raise ValueError("模型配置文件不可用")
        values = {}
        for line in file.read_text().splitlines():
            line = line.strip().removeprefix("export ").strip()
            if not line or line.startswith("#"):
                continue
            name, sep, value = line.partition("=")
            name = name.strip()
            if not sep or name in values:
                raise ValueError("模型配置格式无效")
            values[name] = value.strip().strip("'\"")
        if values.get("AUTODEV3_MODEL", MODEL) != MODEL or values.get(
            "AUTODEV3_BASE_URL", "https://api.deepseek.com"
        ).rstrip("/") not in ("https://api.deepseek.com", "https://api.deepseek.com/v1"):
            raise ValueError("模型配置必须指向官方 deepseek-flash")
        key = values.get("DEEPSEEK_API_KEY")
    if not key or not key.isascii() or not key.isprintable() or " " in key:
        raise ValueError("需要 DEEPSEEK_API_KEY")
    return key


class Budget:
    """Use one database across runs. Failed or interrupted calls keep their reservation."""

    def __init__(self, file: Path, usd: Decimal):
        if not usd.is_finite() or not 0 < usd <= 5:
            raise ValueError("费用上限必须大于 0 且不超过 5 美元")
        self.file = file
        self.limit = int(usd * NANO)
        with closing(sqlite3.connect(file)) as db, db:
            db.execute("CREATE TABLE IF NOT EXISTS budget(id INTEGER PRIMARY KEY, cap INTEGER NOT NULL)")
            db.execute("INSERT OR IGNORE INTO budget VALUES (1,?)", (self.limit,))
            if db.execute("SELECT cap FROM budget WHERE id=1").fetchone() != (self.limit,):
                raise ValueError("必须沿用现有账本的预算上限")
            db.execute("""CREATE TABLE IF NOT EXISTS calls(
                id INTEGER PRIMARY KEY, label TEXT NOT NULL, held INTEGER NOT NULL,
                prompt INTEGER, completion INTEGER, cached INTEGER, model TEXT,
                started TEXT DEFAULT CURRENT_TIMESTAMP)""")

    def reserve(self, label):
        with closing(sqlite3.connect(self.file)) as db, db:
            db.execute("BEGIN IMMEDIATE")
            spent = db.execute(
                "SELECT COALESCE(SUM(held - ? * COALESCE(cached,0)),0) FROM calls",
                (INPUT - CACHE_HIT,),
            ).fetchone()[0]
            if spent + RESERVE > self.limit:
                raise RuntimeError("剩余预算不足以预留下一次调用，已停止")
            return db.execute("INSERT INTO calls(label,held) VALUES(?,?)", (label, RESERVE)).lastrowid

    def settle(self, ticket, model, usage):
        prompt, output = usage["prompt_tokens"], usage["completion_tokens"]
        cached = usage.get("prompt_cache_hit_tokens", 0)
        if (
            not all(type(n) is int for n in (prompt, output, cached))
            or not 0 <= cached <= prompt <= MAX_INPUT
            or not 0 <= output <= MAX_OUTPUT
            or prompt + output != usage["total_tokens"]
            or prompt == 0
        ):
            raise RuntimeError("用量无效，保留整笔预留")
        with closing(sqlite3.connect(self.file)) as db, db:
            row = db.execute(
                """UPDATE calls SET held=?,prompt=?,completion=?,cached=?,model=?
                             WHERE id=? AND prompt IS NULL""",
                (prompt * INPUT + output * OUTPUT, prompt, output, cached, model, ticket),
            )
            if row.rowcount != 1:
                raise RuntimeError("调用账目已关闭或不存在")

    def totals(self, prefix=""):
        with closing(sqlite3.connect(self.file)) as db:
            rows = db.execute(
                """SELECT count(*), count(*) - count(prompt),
                total(prompt), total(completion), total(cached), total(held)
                FROM calls WHERE substr(label,1,length(?))=?""",
                (prefix, prefix),
            ).fetchone()
        totals = dict(
            zip(("calls", "unsettled", "prompt", "completion", "cached", "nanodollars"), map(int, rows))
        )
        totals["peak_nanodollars"] = peak_cost(totals)
        return totals


class Flash:
    def __init__(self, key, budget):
        self.key, self.budget = key, budget

    def _post(self, label, request):
        data = json.dumps(
            dict(request, model=MODEL, thinking={"type": "disabled"}, max_tokens=MAX_OUTPUT),
            ensure_ascii=False,
        ).encode()
        if self.key.encode() in data:
            raise ValueError("拒绝发送包含模型凭据的材料")
        # A reflection can include four complete, separate execution traces.
        if len(data) > (2_500_000 if "response_format" in request else 1_000_000):
            raise ValueError("模型请求材料过大")
        with closing(http.client.HTTPSConnection("api.deepseek.com", timeout=120)) as conn:
            # Only retry the handshake. After the first HTTP byte the request may be billable.
            for attempt in range(3):
                try:
                    conn.connect()
                    break
                except (ConnectionError, TimeoutError):
                    conn.close()
                    if attempt == 2:
                        raise
            ticket = self.budget.reserve(label)
            conn.request(
                "POST",
                "/chat/completions",
                data,
                headers={
                    "Authorization": "Bearer " + self.key,
                    "Content-Type": "application/json",
                },
            )
            response = conn.getresponse()
            if response.status != 200:
                raise RuntimeError(f"DeepSeek 请求失败，HTTP {response.status}，已保留预算")
            raw = response.read(16 * 1024 * 1024)
        if self.key.encode() in raw:
            raise RuntimeError("拒绝保存包含凭据的响应")
        if request.get("stream"):
            events = [s[5:].strip() for s in raw.splitlines() if s.startswith(b"data:")]
            if not events or events[-1] != b"[DONE]":
                raise RuntimeError("响应未完整结束，已保留预算")
            final = json.loads(events[-2])
        else:
            final = json.loads(raw)
        self.budget.settle(ticket, final["model"], final["usage"])
        if final["model"] != MODEL:
            raise RuntimeError("官方响应的模型标识与指定模型不符")
        return raw

    def editor(self, label, instruction, materials):
        raw = self._post(
            label,
            {
                "messages": [
                    {"role": "system", "content": instruction},
                    {"role": "user", "content": json.dumps(materials, ensure_ascii=False)},
                ],
                "response_format": {"type": "json_object"},
            },
        )
        item = json.loads(raw)["choices"][0]
        if item["finish_reason"] != "stop":
            return {}
        try:
            reply = json.loads(item["message"]["content"])
        except (ValueError, TypeError):
            return {}
        return reply if isinstance(reply, dict) else {}

    def executor(self, label, request):
        # Only the JVM's frozen execution interface can cross this boundary.
        body = {
            "stream": True,
            "stream_options": {"include_usage": True},
            "messages": request["messages"],
        }
        if request.get("tools"):
            if any(t.get("type") != "function" for t in request["tools"]):
                raise ValueError("禁止服务端工具")
            body["tools"] = request["tools"]
        return self._post(label, body)


@contextmanager
def endpoint(execute, max_turns=14):
    """Give one CLI process a short-lived loopback capability, never the paid API key."""
    nonce = token_hex(32)
    errors = []
    count = 0

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def do_POST(self):
            nonlocal count
            if self.path != "/v1/chat/completions" or not compare_digest(
                self.headers.get("Authorization", ""), "Bearer " + nonce
            ):
                self.send_error(403)
                return
            try:
                length = int(self.headers["Content-Length"])
                if count >= max_turns:
                    raise TurnLimit("本次执行达到请求次数上限")
                if not 0 < length <= 1_000_000 or errors:
                    raise ValueError("执行请求超出限制")
                data = json.loads(self.rfile.read(length))
                if data.get("model") != MODEL or data.get("stream") is not True:
                    raise ValueError("模型或传输协议错误")
                count += 1
                output = execute(data)
            except Exception as exc:  # noqa: BLE001 - re-raised in the caller after server shutdown
                errors.append(exc)
                self.send_error(400, "Request failed")
                return
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.send_header("Content-Length", str(len(output)))
            self.end_headers()
            self.wfile.write(output)

    with HTTPServer(("127.0.0.1", 0), Handler) as server:
        thread = Thread(target=server.serve_forever, args=(0.05,), daemon=True)
        thread.start()
        try:
            yield {
                "AUTODEV3_MODEL": MODEL,
                "AUTODEV3_API_KEY": nonce,
                "AUTODEV3_API": "openai-completions",
                "AUTODEV3_BASE_URL": f"http://127.0.0.1:{server.server_port}/v1",
            }
        finally:
            server.shutdown()
            thread.join()
            if errors:
                raise errors[0]
