import { fileURLToPath } from "node:url";
import { createAgentSession } from "../../../coding-agent/js/index.mjs";
import { createExtensionResourceLoader } from "../../../coding-agent/js/extensions.mjs";
import { fauxAssistantMessage, registerFauxProvider, streamSimple } from "../../../ai/js/faux.mjs";

// A deterministic, offline transport for exercising the real loader and agent loop.
const source = registerFauxProvider({
  provider: "offline",
  models: ["quick", "deep"].map(id => ({ id, reasoning: true })),
});
const respond = (_context, _options, _state, model) => fauxAssistantMessage(model.id);
source.setResponses([respond, respond]);
const cwd = fileURLToPath(new URL(".", import.meta.url));
let loader;
let session;
try {
  loader = await createExtensionResourceLoader({
    cwd, paths: ["./choose-model.mjs"],
    factories: [pi => pi.registerProvider("offline", { api: source.api, models: source.models, streamSimple })],
  });
  ({ session } = await createAgentSession({ cwd, resourceLoader: loader }));
  if (session.extensionsResult.errors.length) throw new Error(session.extensionsResult.errors[0].error);
  await session.bindExtensions({});
  await session.setModel(session.modelRuntime.getModel("workspace", "auto"));
  for (const level of ["low", "high"]) {
    session.setThinkingLevel(level);
    await session.prompt("Report your model id.");
    const reply = session.messages.at(-1);
    if (reply.stopReason !== "stop") throw new Error(reply.errorMessage);
    console.log(level, session.model.id, "->", session.routedModel.model.id, reply.content[0].text);
  }
} finally {
  session?.dispose();
  await loader?.dispose();
  source.unregister();
}
