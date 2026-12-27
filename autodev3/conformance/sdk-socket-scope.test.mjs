import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
  closeOpenAICodexWebSocketSessions as close, getOpenAICodexWebSocketDebugStats as stats,
  resetOpenAICodexWebSocketDebugStats as reset, stream,
} from "../ai/js/codex-responses.mjs";
import { createAgentSession } from "../coding-agent/js/trusted-local.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const resources = Symbol.for("autodev3.sessionResources");
const model = {
  id: "local", api: "openai-codex-responses", provider: "fixture",
  baseUrl: "https://fixture.invalid", contextWindow: 4096,
};
const terminal = { type: "response.completed", response: { id: "id", status: "completed", usage: { total_tokens: 1 } } };
const token = "aaa." + Buffer.from(JSON.stringify({
  "https://api.openai.com/auth": { chatgpt_account_id: "acc" },
})).toString("base64") + ".bbb";

function fixture(t) {
  const sockets = [];
  const previous = { WebSocket: globalThis.WebSocket, fetch: globalThis.fetch };
  globalThis.fetch = async () => { throw new Error("No HTTP expected"); };
  globalThis.WebSocket = class extends EventTarget {
    closed = 0;
    readyState = 0;
    constructor(url, init) {
      super();
      this.url = url;
      this.headers = init?.headers;
      sockets.push(this);
      queueMicrotask(() => {
        this.readyState = 1;
        this.dispatchEvent(new Event("open"));
      });
    }
    send() {
      queueMicrotask(() => this.dispatchEvent(new MessageEvent("message", { data: JSON.stringify(terminal) })));
    }
    close() { this.closed++; this.readyState = 3; }
  };
  t.after(() => {
    close();
    reset();
    globalThis.WebSocket = previous.WebSocket;
    globalThis.fetch = previous.fetch;
  });
  return sockets;
}

async function workspaceDir(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-socket-scope-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

async function open(t, cwd, extra = {}) {
  const { session } = await createAgentSession({
    cwd, agentDir: cwd, sessionManager: SessionManager.inMemory(cwd, "shared"),
    noTools: "all", model, getApiKey: () => token, ...extra,
  });
  t.after(() => session.dispose());
  return session;
}

test("SDK sessions keep private Codex sockets even when the session name matches", async t => {
  const sockets = fixture(t);
  const cwd = await workspaceDir(t);
  const first = await open(t, cwd);
  const second = await open(t, cwd);
  assert.equal(first.sessionId, "shared");
  assert.equal(second.sessionId, "shared");
  await first.prompt("one");
  await second.prompt("two");
  assert.equal(sockets.length, 2);
  assert.deepEqual(sockets.map(socket => socket.closed), [0, 0]);
  first.dispose();
  assert.equal(sockets[0].closed, 1);
  assert.equal(sockets[1].closed, 0);
  await second.prompt("again");
  assert.equal(sockets.length, 2);
  assert.equal(sockets[1].closed, 0);
  second.dispose();
  assert.equal(sockets[1].closed, 1);
});

test("disposed SDK resources cannot revive a socket and stay off JSON payloads", async t => {
  const sockets = fixture(t);
  const cwd = await workspaceDir(t);
  let captured;
  const session = await open(t, cwd, {
    streamFn(model, context, options) {
      captured = options;
      return stream(model, context, options);
    },
  });
  await session.prompt("one");
  assert.equal(sockets.length, 1);
  assert.equal(captured[resources] instanceof Map, true);
  assert.equal(JSON.stringify(captured).includes("sessionResources"), false);
  const delayed = captured;
  session.dispose();
  assert.equal(sockets[0].closed, 1);
  assert.equal(delayed[resources].closed, true);
  assert.equal(delayed[resources].size, 0);
  assert.throws(() => session.agent.streamFunction(model, { messages: [] }, { apiKey: token }), /disposed/);
  const revived = await stream(model, { messages: [] }, delayed).result();
  assert.equal(revived.stopReason, "error");
  assert.equal(sockets.length, 1);
  assert.equal(sockets[0].closed, 1);
});

test("direct provider calls keep the module pool and original close and stats", async t => {
  const sockets = fixture(t);
  const options = { apiKey: token, transport: "websocket-cached", sessionId: "shared" };
  assert.equal((await stream(model, { messages: [] }, options).result()).stopReason, "stop");
  assert.equal((await stream(model, { messages: [] }, options).result()).stopReason, "stop");
  assert.equal(sockets.length, 1);
  assert.equal(stats("shared").connectionsCreated, 1);
  assert.equal(stats("shared").connectionsReused, 1);
  const cwd = await workspaceDir(t);
  const session = await open(t, cwd);
  await session.prompt("sdk");
  assert.equal(sockets.length, 2);
  session.dispose();
  assert.equal(sockets[0].closed, 0);
  assert.equal(sockets[1].closed, 1);
  close("shared");
  assert.equal(sockets[0].closed, 1);
  reset("shared");
  assert.equal(stats("shared"), undefined);
});
