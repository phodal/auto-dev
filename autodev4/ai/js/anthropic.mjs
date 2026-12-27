import { jsAnthropicStream, jsSafeRetryDiagnostic } from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";
import { AssistantMessageEventStream } from "./events.mjs";
import { request } from "./http.mjs";

function transport(model, options) {
  if (!options.client && !options.fetch && !options.onPayload && !options.onResponse && !options.maxRetries) return undefined;
  return {
    async fetch(url, init) {
      const body = JSON.parse(init.body);
      // The SDK expects betas on the params object, raw HTTP expects a header.
      const beta = init.headers.get("anthropic-beta");
      if (beta) body.betas = beta.split(",").map(value => value.trim()).filter(Boolean);
      const replacement = await options.onPayload?.(body, model);
      const params = { ...(replacement ?? body), stream: true };
      let send;
      if (options.client) {
        const settings = { signal: init.signal, maxRetries: 0 };
        if (options.timeoutMs !== undefined) settings.timeout = options.timeoutMs;
        send = () => options.client.beta.messages.create(params, settings).asResponse();
      } else {
        if (params.betas?.length) init.headers.set("anthropic-beta", params.betas.join(","));
        else init.headers.delete("anthropic-beta");
        delete params.betas;
        init.body = JSON.stringify(params);
        send = () => (options.fetch ?? globalThis.fetch)(url, init);
      }
      try {
        return await request(send, init.signal, model, options, Boolean(options.client));
      } catch (error) {
        this.diagnostic = jsSafeRetryDiagnostic(error);
        throw error;
      }
    },
  };
}

function start(model, context, options, simple) {
  const events = new AssistantMessageEventStream();
  const client = transport(model, options);
  function finish(message) {
    const reason = message.stopReason;
    if (reason === "error" && client?.diagnostic) message.errorMessage = client.diagnostic;
    events.push(reason === "error" || reason === "aborted"
      ? { type: "error", reason, error: message } : { type: "done", reason, message });
  }
  jsAnthropicStream(model, context, options, simple, client, event => events.push(event)).then(
    finish, () => finish({
      role: "assistant", model: model.id, provider: model.provider, api: model.api,
      timestamp: Date.now(), content: [], stopReason: "error", errorMessage: "Invalid Anthropic Messages request",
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

export function anthropicMessagesStreams(settings = {}) {
  return {
    stream: (model, context, options) => stream(model, context, { ...settings, ...options }),
    streamSimple: (model, context, options) => streamSimple(model, context, { ...settings, ...options }),
  };
}

export { stream as streamAnthropic, streamSimple as streamSimpleAnthropic };
