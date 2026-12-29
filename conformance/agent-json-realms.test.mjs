import assert from "node:assert/strict";
import vm from "node:vm";
import { test } from "node:test";
import { Agent } from "../agent/js/index.mjs";

function stream() {
  const message = { role: "assistant", content: [{ type: "text", text: "ok" }], stopReason: "stop" };
  return {
    async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
    async result() { return message; },
  };
}

function open(messages) {
  return new Agent({ streamFn: () => stream(), initialState: { messages } });
}

function proxyList(values, length) {
  return new Proxy(values, {
    get(target, key, receiver) {
      return key === "length" ? length : Reflect.get(target, key, receiver);
    },
  });
}

test("agent accepts JSON.stringify-equivalent boxed roles, proxy lengths and rawJSON", () => {
  const realm = vm.runInNewContext("({ role: Object('user'), n: Object(3), b: Object(false), i: Object(1n) })");
  const custom = Object("admin");
  custom.toString = () => "user";
  const numbered = Object(3);
  numbered.valueOf = () => 7;

  const messages = [
    { role: Object("user"), content: "same-realm", timestamp: 1 },
    { role: realm.role, content: "cross-realm", timestamp: 2, n: realm.n, ok: realm.b },
    { role: custom, content: "custom-toString", timestamp: 3, n: numbered },
    { role: "user", content: proxyList([{ type: "text", text: "len-string" }], "1"), timestamp: 4 },
    { role: "user", content: proxyList([{ type: "text", text: "keep" }, { type: "text", text: "drop" }], 1.9), timestamp: 5 },
    { role: "user", content: proxyList([{ type: "text", text: "none" }], -1), timestamp: 6 },
  ];
  if (typeof JSON.rawJSON === "function") {
    messages.push({ role: JSON.rawJSON('"user"'), content: "raw-json", timestamp: 7 });
  }

  const agent = open(messages);
  assert.equal(agent.state.messages.length, messages.length);
  assert.equal(JSON.parse(JSON.stringify({ role: realm.role })).role, "user");
  assert.equal(JSON.parse(JSON.stringify({ role: custom })).role, "user");
  if (typeof JSON.rawJSON === "function") {
    assert.equal(JSON.parse(JSON.stringify({ role: JSON.rawJSON('"user"') })).role, "user");
  }

  assert.throws(() => open([{ role: "user", content: "bigint", timestamp: 8, n: realm.i }]));
});
