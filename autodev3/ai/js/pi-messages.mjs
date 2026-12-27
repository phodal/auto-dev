import { jsPiMessagesStream } from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";
import { AssistantMessageEventStream } from "./events.mjs";
import { fetchClient } from "./http.mjs";

export class PiMessagesResponseError extends Error {
  constructor(message, code, diagnosticDetails) {
    super(message);
    this.name = "PiMessagesResponseError";
    this.code = code;
    this.diagnosticDetails = diagnosticDetails;
  }
}

export function stream(model, context, options = {}) {
  const events = new AssistantMessageEventStream();
  const { fetch, onPayload, onResponse } = options;
  const client = fetchClient(model, { fetch, onPayload, onResponse });
  function finish(message) {
    const reason = message.stopReason;
    events.push(reason === "error" || reason === "aborted"
      ? { type: "error", reason, error: message } : { type: "done", reason, message });
  }
  jsPiMessagesStream(model, context, options, client, event => events.push(event)).then(
    finish, () => finish({
      role: "assistant", model: model.id, provider: model.provider, api: model.api,
      timestamp: Date.now(), content: [], stopReason: "error", errorMessage: "Invalid pi-messages request",
    }),
  );
  return events;
}

export { stream as streamSimple, stream as streamPiMessages, stream as streamSimplePiMessages };
export const piMessagesApi = () => ({ stream, streamSimple: stream });
