import { transport } from "./openai-transport.mjs";
import { streamOpenAICompletions } from "../ai/js/chat.mjs";
export { convertMessages } from "../ai/js/chat.mjs";

export function stream(model, context, options = {}) {
  return streamOpenAICompletions(model, context, transport(model, options, "chat"));
}
export const streamSimple = stream;
