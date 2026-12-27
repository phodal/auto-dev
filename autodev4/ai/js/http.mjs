import { jsSafeRetryDiagnostic, retryProviderRequest } from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";

function discard(response) {
  // A cancelled tee branch can stay pending until the other reader finishes.
  response?.body?.cancel().catch(() => {});
}

async function report(response, options, model) {
  if (!options.onResponse) return;
  try {
    await options.onResponse({ status: response.status, headers: Object.fromEntries(response.headers) }, model);
  } catch (error) {
    discard(response);
    throw error;
  }
}

// Inspect only a bounded copy of a failed Codex response. Leave the original for
// the portable HTTP decoder and never include provider text in the diagnostic.
async function errorText(response, signal) {
  if (!response.body) return "";
  const reader = response.clone().body.getReader();
  const deadline = AbortSignal.any([signal, AbortSignal.timeout(1000)]);
  const cancel = () => { reader.cancel().catch(() => {}); };
  deadline.addEventListener("abort", cancel, { once: true });
  try {
    const decoder = new TextDecoder();
    let remaining = 16 * 1024;
    let text = "";
    while (remaining > 0 && !deadline.aborted) {
      const { done, value } = await reader.read();
      if (done) break;
      text += decoder.decode(value.subarray(0, remaining), { stream: true });
      remaining -= value.byteLength;
    }
    return text + decoder.decode();
  } finally {
    deadline.removeEventListener("abort", cancel);
    cancel();
  }
}

// Retry acquisition only. A successful response belongs to the stream decoder.
export async function request(send, signal, model, options, sdkClient = false) {
  const codexSse = model.api === "openai-codex-responses";
  const sdk = ["openai-completions", "openai-responses", "anthropic-messages"].includes(model.api);
  if (!sdk && !codexSse) {
    const response = await send();
    await report(response, options, model);
    return response;
  }

  let rejected;
  let failure;
  let attempt = 0;
  let retryBody;
  let response;
  try {
    response = await retryProviderRequest(async () => {
      discard(rejected);
      rejected = failure = retryBody = undefined;
      attempt++;
      signal.throwIfAborted();
      let result;
      try {
        result = await send();
        if (codexSse) {
          await report(result, options, model);
          if (!result.ok && attempt <= options.maxRetries) retryBody = await errorText(result, signal);
        }
      } catch (error) {
        // A supplied SDK client already distinguishes API errors from caller errors.
        if (codexSse) {
          if (result && !result.bodyUsed) discard(result);
          throw error;
        }
        if (sdkClient || (error instanceof Error && "status" in error && "headers" in error)) throw error;
        throw Object.assign(new Error("Connection failed"), { status: undefined, headers: undefined });
      }
      if (result.ok) return result;
      rejected = result;
      failure = Object.assign(new Error("HTTP " + result.status), { status: result.status, headers: result.headers });
      throw failure;
    }, {
      maxRetries: options.maxRetries, maxRetryDelayMs: options.maxRetryDelayMs, signal,
      codexErrorText: codexSse ? () => retryBody : undefined,
      onErrorResponse: sdk && options.onResponse ? info => options.onResponse(info, model) : undefined,
    });
  } catch (error) {
    if (rejected && error === failure && !signal.aborted) return rejected;
    discard(rejected);
    throw error;
  }
  if (sdk) await report(response, options, model);
  return response;
}

export function fetchClient(model, options) {
  if (!options.fetch && !options.onPayload && !options.onResponse && !options.maxRetries) return undefined;
  const client = {
    async fetch(url, init) {
      if (options.onPayload) {
        const body = JSON.parse(init.body);
        const next = await options.onPayload(body, model);
        init.body = JSON.stringify(next === undefined ? body : next);
      }
      const fetch = options.fetch ?? globalThis.fetch.bind(globalThis);
      try {
        return await request(() => fetch(url, init), init.signal, model, options);
      } catch (error) {
        client.diagnostic = jsSafeRetryDiagnostic(error);
        throw error;
      }
    },
  };
  return client;
}
