import { ExtensionHost } from "../../host/js/index.mjs";

const text = value => ({ type: "text", text: value });
const streamFn = model => {
  const message = {
    role: "assistant", model: model.id, api: model.api, provider: model.provider, timestamp: 1,
    content: [text(model.id)], stopReason: "stop",
  };
  return {
    async *[Symbol.asyncIterator]() { yield { type: "done", reason: "stop", message }; },
    result: async () => message,
  };
};
const target = id => ({
  model: { id, provider: "offline", api: "memory", type: "chat" }, streamFn,
});

const host = new ExtensionHost({
  principal: "operator", target: "local", cwd: process.cwd(),
  model: { provider: "router", id: "auto", api: "pi-virtual" },
  streamFn() { throw new Error("top-level stream must stay unused"); },
  pluginGrants: [{ id: "router", virtualModels: [{ provider: "router", id: "auto" }] }],
  modelTargets: [target("small"), target("large")],
});
try {
  await host.reload([{
    id: "router", version: "1.0",
    path: new URL("./model-router.mjs", import.meta.url),
  }]);
  for (const prompt of ["one", "two"]) {
    const run = await host.prompt(prompt);
    const reply = run.messages.find(message => message.role === "assistant");
    if (reply?.stopReason !== "stop") throw new Error(reply?.errorMessage ?? "route failed");
    console.log(prompt, "->", reply.provider + "/" + reply.model);
  }
} finally {
  await host.reload([]);
  host.close();
}
