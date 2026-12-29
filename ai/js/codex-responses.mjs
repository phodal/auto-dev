import { stream as raw, streamSimple as simple } from "./responses.mjs";
import { jsCodexCompressedBody } from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";
export {
  closeOpenAICodexWebSocketSessions, getOpenAICodexWebSocketDebugStats, resetOpenAICodexWebSocketDebugStats,
} from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";

// The host provides credentials for each request. Neither the host environment nor a login store is consulted.
function checkModel(model) {
  if (model.api !== "openai-codex-responses") throw new TypeError("Expected a Codex Responses model");
}

function codexTransport(options) {
  const { onPayload, ...settings } = options;
  const fetch = options.fetch ?? globalThis.fetch.bind(globalThis);
  let compressed;
  return {
    ...settings,
    transport: options.transport ?? (options.fetch ? "sse" : undefined),
    prepareCodexPayload: onPayload,
    fetch(url, init) {
      compressed ??= jsCodexCompressedBody(url, init.body);
      if (!compressed) return fetch(url, init);
      const headers = new Headers(init.headers);
      headers.set("content-encoding", "zstd");
      return fetch(url, { ...init, headers, body: compressed });
    },
  };
}

export function stream(model, context, options = {}) {
  checkModel(model);
  return raw(model, context, codexTransport(options));
}

export function streamSimple(model, context, options = {}) {
  checkModel(model);
  if (!options.apiKey) throw new Error("No API key for provider: " + model.provider);
  return simple(model, context, codexTransport(options));
}

export { streamSimple as streamOpenAICodexResponses, streamSimple as streamSimpleOpenAICodexResponses };
