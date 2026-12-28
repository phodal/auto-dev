import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { JsAgentSession } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createAgentSession } from "../coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";

if (typeof JsAgentSession !== "function") {
  throw new Error("Kotlin AgentSession is unavailable");
}

const model = { provider: "local", id: "demo", api: "test", contextWindow: 4096 };
const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const user = text => ({ role: "user", content: text, timestamp: Date.now() });
const assistant = text => ({
  role: "assistant", model: model.id, api: model.api, provider: model.provider,
  content: [{ type: "text", text }], stopReason: "stop", timestamp: Date.now(),
  usage: { input: 1, output: 1, cacheRead: 0, cacheWrite: 0, totalTokens: 2,
    cost: { input: 0, output: 0, cacheRead: 0, cacheWrite: 0, total: 0 } },
});

async function open(t, factories, extra = {}) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-branch-summary-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  const resourceLoader = await createExtensionResourceLoader({ cwd, factories });
  const sessionManager = SessionManager.inMemory(cwd);
  const { session } = await createAgentSession({
    cwd, model, resourceLoader, sessionManager,
    compaction: { enabled: true, keepRecentTokens: 1 },
    streamFn() { throw new Error("Unexpected model request"); },
    ...extra,
  });
  t.after(() => session.dispose());
  assert.equal(session instanceof JsAgentSession, true);
  return { session, sessionManager };
}

test("empty manual compaction fails without appending an entry or sending a request", async t => {
  const { session, sessionManager } = await open(t, []);
  const leaf = sessionManager.getLeafId();
  await assert.rejects(session.compact(), /Nothing to compact \(session too small\)/);
  assert.equal(sessionManager.getLeafId(), leaf);
  assert.equal(session.isCompacting, false);
});

test("extension branch summary runs through Kotlin navigation and tree events", async t => {
  const seen = [];
  const { session, sessionManager } = await open(t, [
    pi => {
      pi.on("session_before_tree", event => {
        seen.push(["before", event.preparation.userWantsSummary, event.preparation.entriesToSummarize.length]);
        return { summary: { summary: "returned from hook" } };
      });
      pi.on("session_tree", event => seen.push(["tree", event.fromExtension, event.summaryEntry?.summary]));
    },
  ]);
  const targetId = sessionManager.appendMessage(user("kept"));
  sessionManager.appendMessage(assistant("kept reply"));
  sessionManager.appendMessage(user("left behind"));
  const sourceId = sessionManager.appendMessage(assistant("left reply"));
  const result = await session.navigateTree(targetId, { summarize: true });
  assert.equal(result.cancelled, false);
  assert.equal(result.summaryEntry.type, "branch_summary");
  assert.equal(result.summaryEntry.parentId, null);
  assert.equal(result.summaryEntry.fromId, sourceId);
  assert.equal(result.summaryEntry.fromHook, true);
  assert.equal(result.summaryEntry.summary, "returned from hook");
  assert.equal(sessionManager.getLeafId(), result.summaryEntry.id);
  assert.deepEqual(seen, [["before", true, 4], ["tree", true, "returned from hook"]]);
});

test("cancelled tree navigation and extension compaction keep the previous leaf until commit", async t => {
  const compactEvents = [];
  const { session, sessionManager } = await open(t, [
    pi => {
      pi.on("session_before_tree", () => ({ cancel: true }));
      pi.on("session_before_compact", event => {
        compactEvents.push(["before", event.reason, Array.isArray(event.branchEntries)]);
        if (event.customInstructions === "cancel") return { cancel: true };
        return {
          compaction: {
            summary: "compacted by hook",
            firstKeptEntryId: event.preparation.firstKeptEntryId,
            tokensBefore: 7,
          },
        };
      });
      pi.on("session_compact", event => compactEvents.push(["after", event.fromExtension, event.compactionEntry.summary]));
    },
  ]);
  const targetId = sessionManager.appendMessage(user("root"));
  sessionManager.appendMessage(assistant("reply"));
  const leaf = sessionManager.getLeafId();
  const cancelled = await session.navigateTree(targetId, { summarize: true });
  assert.equal(cancelled.cancelled, true);
  assert.equal(sessionManager.getLeafId(), leaf);
  assert.equal(sessionManager.getEntries().some(entry => entry.type === "branch_summary"), false);

  sessionManager.appendMessage(user("again"));
  sessionManager.appendMessage(assistant("again reply"));
  await assert.rejects(session.compact("cancel"), /Compaction cancelled/);
  assert.equal(sessionManager.getEntries().some(entry => entry.type === "compaction"), false);

  const result = await session.compact();
  assert.equal(result.summary, "compacted by hook");
  assert.equal(result.tokensBefore, 7);
  assert.equal(sessionManager.getLeafEntry().fromHook, true);
  const compacted = sessionManager.getLeafId();
  await assert.rejects(session.compact(), /Already compacted/);
  assert.equal(sessionManager.getLeafId(), compacted);
  assert.deepEqual(compactEvents, [
    ["before", "manual", true],
    ["before", "manual", true],
    ["after", true, "compacted by hook"],
  ]);
});
