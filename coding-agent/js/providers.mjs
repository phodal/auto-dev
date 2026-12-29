import { streamOpenAICompletions } from "../../ai/js/chat.mjs";
import { streamOpenAIResponses } from "../../ai/js/responses.mjs";
import { streamAnthropic, streamSimpleAnthropic } from "../../ai/js/anthropic.mjs";
import { streamSimpleMistral } from "../../ai/js/mistral.mjs";
import { streamPiMessages } from "../../ai/js/pi-messages.mjs";
import { streamOpenAICodexResponses } from "../../ai/js/codex-responses.mjs";

export { streamOpenAICompletions, streamOpenAIResponses, streamAnthropic, streamSimpleMistral, streamPiMessages, streamOpenAICodexResponses };

// Resolve at request time so a model switch also changes the wire protocol.
export function streamModel(model, context, options) {
  switch (model.api) {
    case "openai-completions": return streamOpenAICompletions(model, context, options);
    case "openai-responses": return streamOpenAIResponses(model, context, options);
    case "anthropic-messages": return streamSimpleAnthropic(model, context, options);
    case "mistral-conversations": return streamSimpleMistral(model, context, options);
    case "pi-messages": return streamPiMessages(model, context, options);
    case "openai-codex-responses": return streamOpenAICodexResponses(model, context, options);
    default: throw new TypeError("Unsupported model API");
  }
}
