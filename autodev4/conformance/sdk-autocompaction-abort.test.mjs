import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { JsAgentSession } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";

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

function hangUntilAbort(signal) {
  return new Promise((_, reject) => {
    const fail = () => reject(Object.assign(new Error("aborted"), { name: "AbortError" }));
    if (signal?.aborted) fail();
    else signal?.addEventListener("abort", fail, { once: true });
  });
}

function reply(model, text, stopReason = "stop", errorMessage) {
  return {
    role: "assistant", api: model.api, provider: model.provider, model: model.id,
    content: [{ type: "text", text }], stopReason, errorMessage, timestamp: Date.now(), usage,
  };
}

async function open(t, model, streamFn) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-autocompaction-abort-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const { session } = await createAgentSession({
    cwd, model, sessionManager: SessionManager.inMemory(cwd), streamFn,
    compaction: { enabled: true, reserveTokens: 0, keepRecentTokens: 1 },
  });
  t.after(() => session.dispose());
  assert.equal(session instanceof JsAgentSession, true);
  return session;
}

function stream(model, { hangFirstSummary, replyFor }) {
  let hung = false;
  return (_model, context, options) => {
    if (isSummary(context.messages)) {
      if (hangFirstSummary && !hung) {
        hung = true;
        hangFirstSummary.entered.resolve();
        return {
          async *[Symbol.asyncIterator]() { await hangUntilAbort(options?.signal); },
          result: async () => { await hangUntilAbort(options?.signal); return reply(model, "", "aborted"); },
        };
      }
      const message = reply(model, "summary");
      return {
        async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
        result: async () => message,
      };
    }
    const message = replyFor();
    return {
      async *[Symbol.asyncIterator]() { yield { type: "done", reason: message.stopReason, message }; },
      result: async () => message,
    };
  };
}

test("threshold compaction abort lets prompt settle and reuse the session", async t => {
  const model = { provider: "local", id: "demo", api: "test", contextWindow: 40, maxTokens: 20 };
  const hang = { entered: Promise.withResolvers() };
  const session = await open(t, model, stream(model, {
    hangFirstSummary: hang, replyFor: () => reply(model, "ok"),
  }));
  const pending = session.prompt("seed");
  await hang.entered.promise;
  await session.abort();
  await pending;
  assert.equal(session.isIdle, true);
  await session.prompt("again");
  assert.equal(session.messages.at(-1)?.stopReason, "stop");
});

test("overflow compaction abort resolves without a retry request", async t => {
  const model = { provider: "local", id: "demo", api: "test", contextWindow: 1000, maxTokens: 100 };
  const hang = { entered: Promise.withResolvers() };
  let requests = 0;
  const session = await open(t, model, stream(model, {
    hangFirstSummary: hang,
    replyFor: () => (++requests === 1 ? reply(model, "seed") : reply(model, "", "error", "prompt is too long")),
  }));
  await session.prompt("seed");
  const pending = session.prompt("overflow");
  await hang.entered.promise;
  await session.abort();
  await pending;
  assert.equal(requests, 2);
  // Pi omits the failed attempt before starting recovery, including on cancellation.
  assert.equal(session.messages.at(-1)?.role, "user");
  const branch = session.sessionManager.getBranch();
  assert.equal(branch.at(-1)?.type, "context_edit");
  assert.equal(branch.at(-2)?.message?.stopReason, "error");
  assert.equal(branch.at(-2)?.message?.errorMessage, "prompt is too long");
});

test("manual compaction abort still rejects", async t => {
  const model = { provider: "local", id: "demo", api: "test", contextWindow: 1000, maxTokens: 100 };
  const hang = { entered: Promise.withResolvers() };
  const session = await open(t, model, stream(model, {
    hangFirstSummary: hang, replyFor: () => reply(model, "ok"),
  }));
  await session.prompt("one");
  await session.prompt("two");
  const pending = session.compact();
  await hang.entered.promise;
  const aborting = session.abort();
  await assert.rejects(pending, /Compaction cancelled|Summarization aborted|aborted/);
  await aborting;
});
