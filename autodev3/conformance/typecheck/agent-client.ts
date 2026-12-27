// Compile directly against the public ESM entry point without provider packages.
import {
  Agent, DEFAULT_AGENT_IDENTITY, agentLoop, agentLoopContinue, getDefaultStreamFn,
  runAgentLoop, runAgentLoopContinue, runToolCall, setDefaultStreamFn, streamProxy,
  type AgentContext, type AgentEvent, type AgentLoopConfig, type AgentMessage,
  type AgentTool, type AgentToolCall, type AgentToolParams, type AssistantMessage,
  type Message, type Model, type ProxyAssistantMessageEvent, type StreamFn,
} from "../../agent/js/index.mjs";

declare module "../../agent/js/index.mjs" {
  interface CustomAgentMessages {
    annotation: { role: "annotation"; source: string };
  }
}

const parameters = {
  type: "object",
  required: ["paths", "filter"],
  properties: {
    paths: { type: "array", items: { type: "string" } },
    filter: {
      type: "object",
      properties: {
        kind: { enum: ["file", "directory"] },
        limit: { type: ["integer", "null"] },
      },
      required: ["kind"],
    },
    sort: { oneOf: [{ const: "size" }, { const: "name" }] },
  },
} as const;

const list: AgentTool<typeof parameters, { count: number }> = {
  name: "list",
  label: "List paths",
  description: "List the supplied paths",
  parameters,
  prepareArguments: () => ({ paths: [], filter: { kind: "directory" } }),
  async execute(id, { paths, filter, sort }, signal, update) {
    signal?.throwIfAborted();
    const selected = paths.slice(0, filter.limit ?? paths.length);
    if (sort === "name") selected.sort();
    const details = { count: selected.length };
    update?.({ content: [], details });
    return { content: [{ type: "text", text: id + selected.join(",") }], details };
  },
};

// Check optional and readonly modifiers independently of JSON Schema's required list.
type Options = AgentToolParams<{
  "~kind": "Object";
  properties: {
    flags: { "~kind": "Record"; patternProperties: { "^.*$": { "~kind": "Boolean" } } };
    span: { "~kind": "Tuple"; "~readonly": true; items: [{ "~kind": "Integer" }, { "~kind": "Integer" }] };
    tag: { "~kind": "Union"; "~optional": true; anyOf: [{ const: "alpha" }, { const: "beta" }] };
  };
}>;

export function checkTypes(options: Options, agent: Agent, frame: ProxyAssistantMessageEvent) {
  const { flags, span, tag }: {
    flags: Record<string, boolean>; span: [number, number]; tag?: "alpha" | "beta";
  } = options;
  // @ts-expect-error The schema marks this field readonly.
  options.span = span;
  // @ts-expect-error The optional union still restricts its literals.
  options.tag = "other";
  // @ts-expect-error Nested required properties cannot be omitted.
  list.execute("id", { paths: [], filter: {} });
  // @ts-expect-error Array item types must match.
  list.execute("id", { paths: [1], filter: { kind: "file" } });
  // @ts-expect-error Update details use the tool's second type parameter.
  list.execute("id", list.prepareArguments!(null), undefined, result => result.details.count.trim());
  // @ts-expect-error The system prompt is derived from the transcript.
  agent.state.systemPrompt = "replacement";
  // @ts-expect-error Queue policies are a closed set.
  agent.steeringMode = "parallel";
  // @ts-expect-error The proxy accepts serializable request options and a local signal only.
  streamProxy(agent.state.model, { messages: [] }, { proxyUrl: "", authToken: "", onPayload() {} });
  if (frame.type === "toolcall_start") frame.toolName.toUpperCase();
  return { flags, tag };
}

function observe(event: AgentEvent) {
  switch (event.type) {
    case "message_update": {
      const delta = event.assistantMessageEvent;
      if (delta.type === "text_delta") delta.delta.toUpperCase();
      break;
    }
    case "tool_execution_update": event.partialResult.content.slice(); break;
    case "tool_execution_end": event.durationMs?.toFixed(); break;
    case "turn_end": event.toolResults.map(result => result.toolCallId); break;
    case "agent_end": event.messages.slice(); break;
    case "agent_start": case "turn_start": case "message_start": case "message_end": case "tool_execution_start": break;
    default: event satisfies never;
  }
}

export async function client(model: Model, reply: AssistantMessage, call: AgentToolCall) {
  const streamFn: StreamFn = (selected, transcript, options) => {
    selected.id.toUpperCase();
    transcript.messages satisfies Message[];
    options?.signal?.throwIfAborted();
    return {
      async *[Symbol.asyncIterator]() { yield { type: "start" as const, partial: reply }; },
      async result() { return reply; },
    };
  };
  const config = {
    model,
    convertToLlm: messages => messages.filter(message => message.role !== "annotation"),
    prepareNextTurn: turn => ({ messages: turn.newMessages }),
    prepareRequest: ({ model, thinkingLevel }) => ({ model, thinkingLevel }),
    finishTurn: turn => turn.toolResults.length ? { action: "continue" } : { action: "end" },
    beforeToolCall: async ({ toolCall }) => ({ block: !toolCall.name }),
    afterToolCall: async ({ result }) => ({ content: result.content }),
  } satisfies AgentLoopConfig;
  const annotation: AgentMessage = { role: "annotation", source: "editor" };
  const context: AgentContext = { messages: [annotation], tools: [list] };
  setDefaultStreamFn(streamFn);
  const agent = new Agent({
    initialState: { ...context, model, systemPrompt: "List paths", thinkingLevel: "off" },
    streamFn: getDefaultStreamFn(),
    identity: DEFAULT_AGENT_IDENTITY,
    convertToLlm: config.convertToLlm,
    prepareNextTurn: signal => signal?.aborted ? undefined : { model },
    prepareNextTurnWithContext: ({ context }, signal) => signal?.aborted ? undefined : { context },
  });
  agent.streamFunction = streamFn;
  agent.onResponse = response => { response.status.toFixed(); };
  agent.state.tools = [list];
  agent.state.pendingToolCalls.has(call.id);
  const unsubscribe = agent.subscribe((event, signal) => {
    if (!signal.aborted) observe(event);
  });
  await agent.prompt("List", [{ type: "image", mimeType: "image/png", data: "" }]);
  await agent.prompt([annotation]);
  agent.steer(annotation);
  agent.followUp(annotation);
  await agent.continue();
  await agent.waitForIdle();
  unsubscribe();

  const events = agentLoop([annotation], context, config, agent.signal, streamFn);
  for await (const event of events) event satisfies AgentEvent;
  const history: AgentMessage[] = await events.result();
  await agentLoopContinue(context, config).next();
  const emit = (event: AgentEvent) => { event.type.toUpperCase(); };
  await runAgentLoop(history, context, config, emit);
  await runAgentLoopContinue(context, config, emit, undefined, streamFn);
  const outcome = await runToolCall(call, {
    context, tools: [list], assistantMessage: reply, beforeToolCall: config.beforeToolCall,
    onUpdate: partial => { partial.content.slice(); },
  });
  outcome.toolCall.arguments satisfies AgentToolCall["arguments"];
  outcome.result.content.map(block => block.type === "text" ? block.text : block.mimeType);
  const proxy = streamProxy(model, { messages: [reply] }, { proxyUrl: "", authToken: "" });
  const result: AssistantMessage = await proxy.result();
  setDefaultStreamFn(undefined);
  return result;
}
