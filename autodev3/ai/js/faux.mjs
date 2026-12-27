import { JsFauxProvider, jsFauxAssistantMessage, jsFauxToolId } from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";
import { AssistantMessageEventStream } from "./events.mjs";

// Explicit registrations only. This module never resolves a production provider.
const registrations = new Map();

export const fauxText = text => ({ type: "text", text });
export const fauxThinking = thinking => ({ type: "thinking", thinking });
export const fauxToolCall = (name, args, { id } = {}) =>
  ({ type: "toolCall", id: id ?? jsFauxToolId(), name, arguments: args });
export const fauxAssistantMessage = (content, options = {}) => jsFauxAssistantMessage(content, options);

export function registerFauxProvider(options = {}) {
  const core = new JsFauxProvider(options);
  const { api, models } = core;
  const state = {
    get callCount() { return core.callCount; },
    deferredFetchCount: 0,
    cancelledDeferred: [],
  };
  const bind = step => async (context, options, model) => {
    if (typeof step !== "function") return step;
    try {
      return await step(context, options, state, model);
    } catch (error) {
      // Kotlin promises require a Throwable even when a JS factory rejects with a string.
      throw error instanceof Error ? error : new Error(String(error));
    }
  };
  registrations.set(api, core);
  return {
    api, models, state,
    getModel: id => id ? models.find(model => model.id === id) : models[0],
    setResponses: steps => core.queue(steps.map(bind), false),
    appendResponses: steps => core.queue(steps.map(bind), true),
    getPendingResponseCount: () => core.pendingResponseCount,
    unregister() {
      if (registrations.get(api) === core) registrations.delete(api);
    },
  };
}

export function stream(model, context, options) {
  const core = registrations.get(model.api);
  if (!core) throw new Error(`No API provider registered for api: ${model.api}`);
  const result = new AssistantMessageEventStream();
  function finish(message) {
    const reason = message.stopReason;
    result.push(reason === "error" || reason === "aborted"
      ? { type: "error", reason, error: message } : { type: "done", reason, message });
  }
  core.stream(model, context, options, event => result.push(event)).then(finish, error => {
    finish({ ...fauxAssistantMessage([], { stopReason: "error", errorMessage: error?.message ?? String(error) }),
      api: core.api, provider: core.models[0].provider, model: model.id });
  });
  return result;
}

export async function complete(model, context, options) {
  return stream(model, context, options).result();
}

export { complete as completeSimple, stream as streamSimple };
