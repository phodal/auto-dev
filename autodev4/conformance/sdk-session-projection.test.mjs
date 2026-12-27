import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { JsAgentSession } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";

if (typeof JsAgentSession !== "function") {
  throw new Error("Kotlin AgentSession is unavailable");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const usage = {
  input: 50, output: 10, cacheRead: 0, cacheWrite: 0, totalTokens: 60,
  cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 },
};

function textOf(content) {
  if (typeof content === "string") return content;
  if (Array.isArray(content)) return content.map(part => part?.text ?? "").join("");
  return "";
}

function isSummary(messages) {
  return textOf(messages?.[0]?.content).includes("context summarization assistant");
}

function reply(model, text, stopReason = "stop", errorMessage) {
  return {
    role: "assistant", api: model.api, provider: model.provider, model: model.id,
    content: [{ type: "text", text }], stopReason, errorMessage, timestamp: Date.now(), usage,
  };
}

function roles(messages) {
  return [...messages].map(message => message.role + (message.stopReason ? ":" + message.stopReason : ""));
}

function streamOf(model, replyFor) {
  return (_model, context) => {
    const message = isSummary(context.messages) ? reply(model, "summary") : replyFor();
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; },
      result: async () => message,
    };
  };
}

async function open(t, options) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-session-projection-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const { session } = await createAgentSession({
    cwd, sessionManager: SessionManager.inMemory(cwd), ...options,
  });
  t.after(() => session.dispose());
  assert.equal(session instanceof JsAgentSession, true);
  return session;
}

test("retry wait publishes the omitted transcript and keeps live host attachments", async t => {
  const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096, maxTokens: 256 };
  const attachment = { kind: "retry-host" };
  let calls = 0;
  const session = await open(t, {
    model,
    settingsManager: SettingsManager.inMemory({ retry: { enabled: true, maxRetries: 2, baseDelayMs: 80 } }),
    streamFn: streamOf(model, () => (++calls === 1
      ? reply(model, "", "error", "overloaded_error")
      : reply(model, "recovered"))),
  });
  let kept;
  let duringStart;
  const later = [];
  session.subscribe(event => {
    if (event.type === "message_end" && event.message.role === "user") {
      event.message.hostAttachment = attachment;
      kept = event.message;
    }
    if (event.type === "auto_retry_start") duringStart = roles(session.messages);
    if (event.type === "agent_end" || event.type === "auto_retry_end") later.push(roles(session.messages));
  });
  const pending = session.prompt("retry-me");
  await new Promise(resolve => {
    const stop = session.subscribe(event => {
      if (event.type === "auto_retry_start") {
        stop();
        resolve();
      }
    });
  });
  // Pi keeps the failed attempt visible to auto_retry_start listeners, then omits it before sleeping.
  assert.deepEqual(duringStart, ["system", "user", "assistant:error"]);
  await new Promise(resolve => setTimeout(resolve, 20));
  assert.deepEqual(roles(session.messages), ["system", "user"]);
  assert.deepEqual(roles(session.messages), roles(session.sessionManager.buildSessionProjection().messages));
  assert.equal(session.messages.includes(kept), true);
  assert.equal(kept.hostAttachment, attachment);
  const held = session.messages;
  await pending;
  assert.equal(calls, 2);
  assert.deepEqual(later.at(-2), ["system", "user", "assistant:stop"]);
  assert.deepEqual(later.at(-1), ["system", "user", "assistant:stop"]);
  assert.deepEqual(roles(session.messages), ["system", "user", "assistant:stop"]);
  assert.equal(held.includes(kept), true);
});

test("auto compaction events expose the same projected snapshot as Pi", async t => {
  const model = { provider: "local", id: "demo", api: "test", contextWindow: 8192, maxTokens: 512 };
  const attachment = { kind: "compact-host" };
  const session = await open(t, {
    model,
    settingsManager: SettingsManager.inMemory({
      compaction: { enabled: true, reserveTokens: 0, keepRecentTokens: 2200 },
      retry: { enabled: false },
    }),
    streamFn: streamOf(model, () => ({
      ...reply(model, "ok"), usage: { ...usage, input: 9000, totalTokens: 9010 },
    })),
  });
  let kept;
  const snapshots = [];
  session.subscribe(event => {
    if (event.type === "message_end" && event.message.role === "assistant") {
      event.message.hostAttachment = attachment;
      kept = event.message;
    }
    if (event.type === "compaction_start" || event.type === "compaction_end") {
      snapshots.push({
        type: event.type,
        roles: roles(session.messages),
        projected: roles(session.sessionManager.buildSessionProjection().messages),
        kept: kept != null && session.messages.includes(kept),
        attachment: kept?.hostAttachment === attachment,
      });
    }
  });
  // Leave a real prefix to summarize and a long custom turn at the retention boundary.
  session.sessionManager.appendMessage({ role: "user", content: "history", timestamp: 1 });
  await session.sendCustomMessage({ customType: "note", content: "keep-me".repeat(2000), display: true, details: { n: 1 } });
  await session.prompt("seed");
  const start = snapshots.find(item => item.type === "compaction_start");
  const end = snapshots.find(item => item.type === "compaction_end");
  assert.equal(start.roles.includes("compactionSummary"), false);
  assert.deepEqual(start.roles, start.projected);
  assert.equal(end.roles.includes("compactionSummary"), true);
  assert.deepEqual(end.roles, end.projected);
  assert.equal(end.kept, true);
  assert.equal(end.attachment, true);
  assert.equal(session.messages.some(message => message.role === "custom" && message.customType === "note"), true);
});

test("overflow recovery omits the failed attempt before compaction_start", async t => {
  const model = { provider: "local", id: "demo", api: "test", contextWindow: 1000, maxTokens: 100 };
  let requests = 0;
  const session = await open(t, {
    model,
    settingsManager: SettingsManager.inMemory({
      compaction: { enabled: true, reserveTokens: 0, keepRecentTokens: 1 },
      retry: { enabled: false },
    }),
    streamFn: streamOf(model, () => (++requests === 1 ? reply(model, "seed") : reply(model, "", "error", "prompt is too long"))),
  });
  await session.prompt("seed");
  let start;
  session.subscribe(event => {
    if (event.type === "compaction_start") {
      start = {
        roles: roles(session.messages),
        projected: roles(session.sessionManager.buildSessionProjection().messages),
      };
    }
  });
  await session.prompt("overflow");
  assert.equal(start.roles.includes("assistant:error"), false);
  assert.deepEqual(start.roles, start.projected);
  assert.equal(session.messages.some(message => message.role === "compactionSummary"), true);
});
