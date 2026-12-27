import { jsMistralStream } from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";
import { AssistantMessageEventStream } from "./events.mjs";
import { fetchClient } from "./http.mjs";

// Pi's onPayload hook uses the Mistral SDK spelling. Translate only known envelope fields,
// leaving all user-defined property names inside schemas and arguments untouched.
const topLevel = [
  "topP", "maxTokens", "randomSeed", "responseFormat", "toolChoice", "presencePenalty",
  "frequencyPenalty", "parallelToolCalls", "reasoningEffort", "promptMode", "promptCacheKey", "safePrompt",
];
const contentFields = ["imageUrl", "documentUrl", "documentName", "fileId", "referenceIds", "inputAudio"];

function payloadNames(source, wire) {
  function rename(value, keys) {
    const next = { ...value };
    for (const sdk of keys) {
      const http = sdk === "schemaDefinition" ? "schema" : sdk.replace(/[A-Z]/g, letter => "_" + letter.toLowerCase());
      const [from, to] = wire ? [sdk, http] : [http, sdk];
      if (!Object.hasOwn(next, from)) continue;
      next[to] = next[from];
      delete next[from];
    }
    return next;
  }
  const payload = rename(source, topLevel);
  payload.messages = source.messages.map(entry => {
    const message = rename(entry, ["toolCalls", "toolCallId"]);
    if (Array.isArray(entry.content)) message.content = entry.content.map(part => rename(part, contentFields));
    return message;
  });
  const format = wire ? "response_format" : "responseFormat";
  const schema = wire ? "json_schema" : "jsonSchema";
  if (payload[format]) {
    const next = rename(payload[format], ["jsonSchema"]);
    if (next[schema]) next[schema] = rename(next[schema], ["schemaDefinition"]);
    payload[format] = next;
  }
  return payload;
}

function start(model, context, options, simple) {
  const events = new AssistantMessageEventStream();
  const client = fetchClient(model, !options.onPayload ? options : {
    ...options,
    async onPayload(body) {
      const sdk = payloadNames(body, false);
      const replacement = await options.onPayload(sdk, model);
      return { ...payloadNames(replacement ?? sdk, true), stream: true };
    },
  });
  function finish(message) {
    const reason = message.stopReason;
    events.push(reason === "error" || reason === "aborted"
      ? { type: "error", reason, error: message } : { type: "done", reason, message });
  }
  jsMistralStream(model, context, options, simple, client, event => events.push(event)).then(
    finish, () => finish({
      role: "assistant", model: model.id, provider: model.provider, api: model.api,
      timestamp: Date.now(), content: [], stopReason: "error", errorMessage: "Invalid Mistral request",
    }),
  );
  return events;
}

export function stream(model, context, options = {}) {
  return start(model, context, options, false);
}

export function streamSimple(model, context, options = {}) {
  return start(model, context, options, true);
}

export { stream as streamMistral, streamSimple as streamSimpleMistral };
