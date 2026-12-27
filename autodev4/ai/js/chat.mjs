import { jsChatCompletion } from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";
import { AssistantMessageEventStream } from "./events.mjs";
import { fetchClient } from "./http.mjs";
export { jsConvertChatMessages as convertMessages } from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";

// The async iterator exposes the same frames as the portable ModelStream.
export function streamOpenAICompletions(model, context, options = {}) {
  const stream = new AssistantMessageEventStream();
  const client = fetchClient(model, options);
  function finish(message) {
    const reason = message.stopReason;
    if (reason === "error" && client?.diagnostic) message.errorMessage = client.diagnostic;
    stream.push(reason === "error" || reason === "aborted"
      ? { type: "error", reason, error: message } : { type: "done", reason, message });
  }
  jsChatCompletion(model, context, options, event => stream.push(event), client).then(finish, () => {
    finish({ role: "assistant", api: model.api, provider: model.provider, model: model.id,
      content: [], timestamp: Date.now(), stopReason: "error", errorMessage: "Invalid chat completion request" });
  });
  return stream;
}

export { streamOpenAICompletions as stream, streamOpenAICompletions as streamSimple };
