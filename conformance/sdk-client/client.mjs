import assert from "node:assert/strict";
import * as sdk from "@unit-mesh/autodev-sdk";
import * as core from "@unit-mesh/autodev-sdk/core";
import * as browser from "@unit-mesh/autodev-sdk/browser";
import * as host from "@unit-mesh/autodev-sdk/host";
import * as extensions from "@unit-mesh/autodev-sdk/extensions";
import { Agent, setDefaultStreamFn } from "@unit-mesh/autodev-sdk/agent";
import { compile } from "@unit-mesh/autodev-sdk/schema";

const isBrowser = process.argv[2] === "browser";
assert.equal(typeof compile, "function");
assert.equal(typeof host.ExtensionHost, "function");
assert.equal(typeof extensions.createExtensionResourceLoader, "function");
assert.equal("loadExtensionModule" in host, !isBrowser);
assert.equal("createReadTool" in sdk, !isBrowser);
assert.equal("createExtensionResourceLoader" in sdk, isBrowser);
assert.equal("open" in browser.SessionManager, false);
assert.equal("open" in core.SessionManager, false);
if (!isBrowser) {
  const node = await import("@unit-mesh/autodev-sdk/node");
  assert.equal(node.createAgentSession, sdk.createAgentSession);
  assert.equal(typeof node.SessionManager.open, "function");
  assert.equal(typeof (await import("@unit-mesh/autodev-sdk/trusted-local")).createAllTools, "function");
  assert.equal(typeof (await import("@unit-mesh/autodev-sdk/runtime")).createAgentSessionServices, "function");
  assert.equal(typeof (await import("@unit-mesh/autodev-sdk/model-runtime")).ModelRuntime, "function");
}
const model = { id: "fixture", provider: "fixture", api: "fixture" };
const streamFn = () => {
  const message = { role: "assistant", content: [{ type: "text", text: "ok" }], stopReason: "stop",
    timestamp: 1, api: model.api, provider: model.provider, model: model.id };
  return { async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; }, result: async () => message };
};
setDefaultStreamFn(streamFn);
assert.equal(new sdk.Agent().streamFunction, streamFn);
const agent = new Agent({ initialState: { model } });
const sessionManager = core.SessionManager.inMemory("/workspace");
assert.ok(sessionManager instanceof sdk.SessionManager);
const { session } = await sdk.createAgentSession({ agent, sessionManager });
try {
  await session.prompt("hello");
  assert.equal(session.messages.at(-1)?.stopReason, "stop");
  assert.equal(session.getLastAssistantText(), "ok");
  await session.abort();
} finally {
  session.dispose();
  setDefaultStreamFn(undefined);
}
const loader = await browser.createExtensionResourceLoader({ paths: ["unbound.mjs"] });
try {
  assert.match(loader.getExtensions().errors[0].error, /host importer/);
} finally {
  await loader.dispose();
}
