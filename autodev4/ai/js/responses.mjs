import { fetchClient } from "./http.mjs";
import {
  JsResponsesEventDecoder, jsResponsesPrompt, jsResponsesStream, jsResponsesTools, jsResponsesToolSupport,
  jsResponsesGrammar, jsResponsesGrammarInput, jsResponsesToolInput, jsResponsesStrictSchema, jsResponsesStrict,
} from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";
import { AssistantMessageEventStream } from "./events.mjs";

export {
  jsResponsesStrictSchema as makeStrictJsonSchema,
  jsResponsesStrict as resolveJsonSchemaStrictSampling,
  jsResponsesGrammar as resolveGrammarConstrainedSampling,
  jsResponsesToolInput as getGrammarToolInput,
};

export const appendGrammarToolInputJsonDelta = (buffer, property, delta) =>
  jsResponsesGrammarInput(buffer, property, delta, false);
export const closeGrammarToolInputJson = (buffer, property, final) =>
  jsResponsesGrammarInput(buffer, property, final, true);

export function createGrammarToolInputProperties(tools, supported) {
  const properties = new Map();
  for (const tool of tools) {
    const grammar = jsResponsesGrammar(tool, supported);
    if (grammar) properties.set(tool.name, grammar.inputProperty);
  }
  return properties;
}

export const getJsonSchemaToolParameters = (tool, strict) =>
  strict === true ? jsResponsesStrictSchema(tool.parameters) : tool.parameters;

export const prefersJsonSchemaStrictSampling = tool =>
  tool.constrainedSampling?.type === "json_schema" && tool.constrainedSampling.strict === "prefer";

function wireOptions(options) {
  const properties = options?.grammarToolInputProperties;
  return { ...options, grammarToolInputProperties: properties && Object.fromEntries(properties) };
}

export function getResponsesToolSupport(options = {}) {
  return jsResponsesToolSupport(options);
}

export function convertResponsesTools(tools, options = {}) {
  return jsResponsesTools(tools, options);
}

export function prepareResponsesPrompt(model, context, providers, options) {
  return jsResponsesPrompt(model, context, [...providers], wireOptions(options));
}

export function convertResponsesMessages(model, context, providers, options) {
  return prepareResponsesPrompt(model, context, providers, options).input;
}

// Preserve JS reference identity for completed calls as subsequent immutable KMP snapshots arrive.
export async function processResponsesStream(events, output, stream, model, options = {}) {
  const calls = new Map();
  function apply(snapshot) {
    for (const [index, call] of calls) snapshot.content[index] = call;
    delete output.errorMessage;
    Object.assign(output, snapshot);
  }
  const decoder = new JsResponsesEventDecoder(model, output, wireOptions(options), event => {
    apply(event.partial);
    event.partial = output;
    if (event.type === "toolcall_end") {
      event.toolCall = output.content[event.contentIndex];
      calls.set(event.contentIndex, event.toolCall);
    }
    stream.push(event);
  });
  let last;
  for await (const event of events) {
    await options.onProviderStreamEvent?.(event, model);
    last = event;
    if (await decoder.push(event)) break;
  }
  const { message, rejected } = await decoder.finish();
  apply(message);
  if (rejected) {
    // Only this low-level API takes events already owned by the caller. Network streams
    // use the redacted errors from the portable provider and never enter this function.
    const problem = last?.response?.error;
    if (problem?.code && problem.message) throw new Error(`${problem.code}: ${problem.message}`);
    throw new Error(message.errorMessage);
  }
}

function start(model, context, options, simple) {
  const events = new AssistantMessageEventStream();
  const client = fetchClient(model, options);
  function finish(message) {
    const reason = message.stopReason;
    if (reason === "error" && client?.diagnostic) message.errorMessage = client.diagnostic;
    events.push(reason === "error" || reason === "aborted"
      ? { type: "error", reason, error: message } : { type: "done", reason, message });
  }
  jsResponsesStream(model, context, options, simple, client, event => events.push(event)).then(
    finish, () => finish({
      role: "assistant", model: model.id, provider: model.provider, api: model.api,
      timestamp: Date.now(), content: [], stopReason: "error", errorMessage: "Invalid OpenAI Responses request",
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

export { streamSimple as streamOpenAIResponses, streamSimple as streamSimpleOpenAIResponses };
