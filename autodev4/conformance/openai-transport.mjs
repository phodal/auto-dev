import { vi } from "vitest";
import { withPiIdentity } from "./identity.mjs";
import OpenAI from "../../build/pi-reference/node_modules/openai/index.mjs";
// Upstream tests replace either Fetch or the SDK. Bridge only the test transport.
// The Kotlin provider still owns the HTTP payload, SSE parsing and terminal state.
export function transport(model, options, api) {
  options = withPiIdentity(model, options);
  if (options.fetch || vi.isMockFunction(globalThis.fetch)) return options;
  const host = model.baseUrl && new URL(model.baseUrl).hostname;
  if (["localhost", "127.0.0.1", "[::1]"].includes(host)) return options;
  return {
    ...options,
    env: options.env ?? { PI_CACHE_RETENTION: process.env.PI_CACHE_RETENTION },
    async fetch(url, init) {
      const defaultHeaders = Object.fromEntries(init.headers);
      // Fetch lowercases header names and drops explicitly unset headers. Preserve SDK override semantics.
      for (const [name, value] of Object.entries({ ...model.headers, ...options.headers })) {
        if (name.toLowerCase() !== name) delete defaultHeaders[name.toLowerCase()];
        defaultHeaders[name] = init.headers.get(name) ?? value;
      }
      const sdk = new OpenAI({
        apiKey: options.apiKey,
        baseURL: model.baseUrl,
        defaultHeaders,
        fetch: async () => { throw new Error("Live provider requests are disabled in conformance"); },
      });
      const service = api === "chat" ? sdk.chat.completions : sdk.responses;
      const request = service.create(JSON.parse(init.body), { signal: init.signal, maxRetries: 0 });
      const { data, response } = await request.withResponse();
      const encoder = new TextEncoder();
      const source = data[Symbol.asyncIterator]();
      return new Response(new ReadableStream({
        async pull(controller) {
          const next = await source.next();
          if (next.done) controller.close();
          else controller.enqueue(encoder.encode("data: " + JSON.stringify(next.value) + "\n\n"));
        },
        cancel: () => source.return?.(),
      }), { status: response.status, headers: response.headers });
    },
  };
}
