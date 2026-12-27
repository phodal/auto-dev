import { jsChatCompletion } from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";
import { AssistantMessageEventStream } from "./events.mjs";

// The async iterator exposes the same frames as the portable ModelStream.
export function streamOpenAICompletions(model, context, options = {}) {
  const stream = new AssistantMessageEventStream();
  function finish(message) {
    const reason = message.stopReason;
    stream.push(reason === "error" || reason === "aborted"
      ? { type: "error", reason, error: message } : { type: "done", reason, message });
  }
  jsChatCompletion(model, context, options, event => stream.push(event)).then(finish, () => {
    finish({ role: "assistant", api: model.api, provider: model.provider, model: model.id,
      content: [], timestamp: Date.now(), stopReason: "error", errorMessage: "Invalid chat completion request" });
  });
  return stream;
}
