// Public data contracts for the JS bridge. This file also works as a standalone types.ts.
export type JsonValue = null | boolean | number | string | readonly JsonValue[] | JsonObject;
export type JsonObject = { [key: string]: JsonValue };
export type ThinkingLevel = "off" | "minimal" | "low" | "medium" | "high" | "xhigh" | "max";
export type ThinkingBudgets = Partial<Record<"minimal" | "low" | "medium" | "high", number>>;
export type Transport = "auto" | "sse" | "websocket" | "websocket-cached";
export type QueueMode = "all" | "one-at-a-time";
export type ToolExecutionMode = "parallel" | "sequential";

export interface ClientIdentity {
  attribution?: { name: string; url: string; categories?: string[] } | null;
  userAgent?: "short" | "detailed" | { custom: string };
  client?: string;
  version?: string;
}

interface TokenCounts {
  input: number;
  output: number;
  cacheRead: number;
  cacheWrite: number;
}

export interface Usage extends TokenCounts {
  totalTokens: number;
  cacheWrite1h?: number;
  reasoning?: number;
  imageOutput?: number;
  cost: TokenCounts & { total: number; totalFromProvider?: boolean };
}

export interface Model<Api extends string = string> {
  type?: "chat";
  id: string;
  name: string;
  api: Api;
  provider: string;
  baseUrl: string;
  reasoning: boolean;
  input: ("text" | "image")[];
  inputLimits?: {
    maxRequestBytes?: number;
    images?: {
      maxPerMessage?: number;
      maxPerRequest?: number;
      resize?: { maxWidth?: number; maxHeight?: number; maxBytes?: number; jpegQuality?: number };
    };
  };
  cost: TokenCounts & { imageOutput?: number; tiers?: (TokenCounts & { inputTokensAbove: number })[] };
  contextWindow: number;
  maxTokens: number;
  headers?: Record<string, string>;
  rank?: number;
  label?: string;
  thinkingLevelMap?: Partial<Record<ThinkingLevel, string | null>>;
  promptCache?: { short?: number; long?: number };
  samplingParams?: Record<string, unknown>;
  samplingParamsByThinkingLevel?: Partial<Record<ThinkingLevel, Record<string, unknown>>>;
  compat?: object;
}

export interface TextContent {
  type: "text";
  text: string;
  textSignature?: string;
}

export interface ImageContent {
  type: "image";
  data: string;
  mimeType: string;
}

export interface ThinkingContent {
  type: "thinking";
  thinking: string;
  thinkingSignature?: string;
  redacted?: boolean;
}

export interface AgentToolCall {
  type: "toolCall";
  id: string;
  name: string;
  arguments: JsonObject;
  thoughtSignature?: string;
  namespace?: string;
  argumentsError?: string;
}

export interface Tool<Schema extends object = object> {
  name: string;
  description: string;
  parameters: Schema;
  constrainedSampling?: false
    | { type: "json_schema"; strict: "prefer" | "require" }
    | { type: "grammar"; variants: Partial<Record<"openai_lark" | "openai_regex", string>> };
}

export interface SystemMessage {
  role: "system";
  content: string | TextContent[];
  sections?: Record<string, string | null>;
  toolsAdded?: Tool[];
  toolsRemoved?: { name: string }[];
  timestamp: number;
}

export interface UserMessage {
  role: "user";
  content: string | (TextContent | ImageContent)[];
  timestamp: number;
}

type CompletionReason = "stop" | "length" | "toolUse" | "deferred";
type FailureReason = "error" | "aborted";
export type StopReason = "pending" | CompletionReason | FailureReason;

export interface AssistantMessage {
  role: "assistant";
  content: (TextContent | ThinkingContent | AgentToolCall)[];
  api: string;
  provider: string;
  model: string;
  responseId?: string;
  responseModel?: string;
  providerThinkingLevel?: string;
  thinkingLevel?: ThinkingLevel;
  diagnostics?: {
    type: string;
    timestamp: number;
    error?: { name?: string; message: string; stack?: string; code?: string | number };
    details?: JsonObject;
  }[];
  usage: Usage;
  stopReason: StopReason;
  deferred?: {
    provider: string;
    modelId: string;
    api: string;
    id: string;
    expiresAt?: number;
    pollAfterMs?: number;
    data?: JsonValue;
  };
  errorMessage?: string;
  rawStopReason?: string;
  endTurn?: boolean;
  timestamp: number;
  durationMs?: number;
}

export interface ToolResultMessage {
  role: "toolResult";
  toolCallId: string;
  toolName: string;
  content: (TextContent | ImageContent)[];
  details?: JsonValue;
  usage?: Usage;
  nestedCalls?: {
    complete: boolean;
    calls: {
      id: string;
      name: string;
      arguments?: JsonObject;
      argumentsBytes?: number;
      status: "ok" | "error" | "unfinished";
      durationMs?: number;
      error?: string;
    }[];
  };
  isError: boolean;
  timestamp: number;
  durationMs?: number;
}

export type Message = SystemMessage | UserMessage | AssistantMessage | ToolResultMessage;

/** Augment this interface with application-specific message types. */
export interface CustomAgentMessages {}
export type AgentMessage = Message | CustomAgentMessages[keyof CustomAgentMessages];

export interface TranscriptContext {
  messages: Message[];
}

export interface SimpleStreamOptions {
  signal?: AbortSignal;
  telemetry?: object;
  apiKey?: string;
  fetch?: typeof globalThis.fetch;
  env?: Record<string, string>;
  headers?: Record<string, string | null>;
  identity?: ClientIdentity;
  timeoutMs?: number;
  maxRetries?: number;
  maxRetryDelayMs?: number;
  onPayload?: (payload: unknown, model: Model) => unknown;
  onResponse?: (response: { status: number; headers: Record<string, string> }, model: Model) => void | Promise<void>;
  onProviderStreamEvent?: (data: unknown, model: Model) => void | Promise<void>;
  temperature?: number;
  samplingParams?: Record<string, unknown>;
  maxTokens?: number;
  transport?: Transport;
  cacheRetention?: "none" | "short" | "long";
  sessionId?: string;
  disableContinuation?: boolean;
  websocketConnectTimeoutMs?: number;
  metadata?: Record<string, unknown>;
  toolChoice?: "auto" | "none";
  reasoning?: Exclude<ThinkingLevel, "off">;
  deferred?: boolean | { window?: "15m" | "1h" | "24h" };
  thinkingBudgets?: ThinkingBudgets;
}

export type AssistantMessageEvent =
  | { type: "start"; partial: AssistantMessage }
  | { type: "text_start"; contentIndex: number; partial: AssistantMessage }
  | { type: "text_delta"; contentIndex: number; delta: string; partial: AssistantMessage }
  | { type: "text_end"; contentIndex: number; content: string; partial: AssistantMessage }
  | { type: "thinking_start"; contentIndex: number; partial: AssistantMessage }
  | { type: "thinking_delta"; contentIndex: number; delta: string; partial: AssistantMessage }
  | { type: "thinking_end"; contentIndex: number; content: string; partial: AssistantMessage }
  | { type: "toolcall_start"; contentIndex: number; partial: AssistantMessage }
  | { type: "toolcall_delta"; contentIndex: number; delta: string; partial: AssistantMessage }
  | { type: "toolcall_end"; contentIndex: number; toolCall: AgentToolCall; partial: AssistantMessage }
  | { type: "done"; reason: CompletionReason; message: AssistantMessage }
  | { type: "error"; reason: FailureReason; error: AssistantMessage };

export interface ResultStream<Event, Result> extends AsyncIterableIterator<Event, void> {
  push(event: Event): void;
  end(result?: Result): void;
  result(): Promise<Result>;
}

export type AssistantMessageEventStream = ResultStream<AssistantMessageEvent, AssistantMessage>;

// A host-provided stream only has to support consumption and result retrieval.
export type AssistantMessageSource = AsyncIterable<AssistantMessageEvent> & Pick<AssistantMessageEventStream, "result">;

export type StreamFn = (
  model: Model, context: TranscriptContext, options?: SimpleStreamOptions
) => AssistantMessageSource | Promise<AssistantMessageSource>;

// Proxy frames travel over the wire without the accumulated partial message.
export type ProxyAssistantMessageEvent =
  | { type: "start" }
  | { type: "text_start"; contentIndex: number }
  | { type: "text_delta"; contentIndex: number; delta: string }
  | { type: "text_end"; contentIndex: number; contentSignature?: string }
  | { type: "thinking_start"; contentIndex: number }
  | { type: "thinking_delta"; contentIndex: number; delta: string }
  | { type: "thinking_end"; contentIndex: number; contentSignature?: string }
  | { type: "toolcall_start"; contentIndex: number; id: string; toolName: string }
  | { type: "toolcall_delta"; contentIndex: number; delta: string }
  | { type: "toolcall_end"; contentIndex: number; toolCall: AgentToolCall }
  | { type: "done"; reason: Exclude<CompletionReason, "deferred">; usage: Usage; providerThinkingLevel?: string }
  | { type: "error"; reason: FailureReason; errorMessage?: string; usage: Usage; providerThinkingLevel?: string };

export interface ProxyStreamOptions extends Pick<SimpleStreamOptions,
  "temperature" | "samplingParams" | "maxTokens" | "reasoning" | "cacheRetention" | "sessionId" |
  "disableContinuation" | "headers" | "metadata" | "transport" | "thinkingBudgets" | "maxRetryDelayMs" | "signal"
> {
  authToken: string;
  proxyUrl: string;
}

// TypeBox 1 marks individual properties. Plain JSON Schema lists required keys on the parent.
type KeysMarked<P, Marker> = {
  [K in keyof P]-?: P[K] extends Marker ? K : never
}[keyof P];
type RequiredKeys<S, P> = S extends { "~kind": "Object" }
  ? Exclude<keyof P, KeysMarked<P, { "~optional": true }>>
  : S extends { required: readonly (infer K)[] }
    ? string extends K ? never : Extract<keyof P, K>
    : never;
type Simplify<T> = { [K in keyof T]: T[K] };
type ObjectFields<P, Required extends keyof P, Fixed extends keyof P> = Simplify<
  { [K in Exclude<Required, Fixed>]: SchemaValue<P[K]> } &
  { [K in Exclude<keyof P, Required | Fixed>]?: SchemaValue<P[K]> } &
  { readonly [K in Extract<Required, Fixed>]: SchemaValue<P[K]> } &
  { readonly [K in Exclude<Fixed, Required>]?: SchemaValue<P[K]> }
>;

type RecordKey<K> = K extends "^-?(?:0|[1-9][0-9]*)$" | "^-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?$"
  ? number : string;
type ObjectValue<S> =
  S extends { properties: infer P } ? keyof P extends never ? object
    : ObjectFields<P, RequiredKeys<S, P>, KeysMarked<P, { "~readonly": true }>>
  : S extends { patternProperties: infer P } ? Record<RecordKey<keyof P>, SchemaValue<P[keyof P]>>
  : S extends { additionalProperties: infer V } ? Record<string, SchemaValue<V>>
  : Record<string, unknown>;

type TupleValue<I extends readonly unknown[]> = { -readonly [N in keyof I]: SchemaValue<I[N]> };
type ArrayValue<S> =
  S extends { prefixItems: infer I extends readonly unknown[] } ? TupleValue<I>
  : S extends { items: infer I extends readonly unknown[] } ? TupleValue<I>
  : S extends { items: infer I } ? SchemaValue<I>[]
  : unknown[];

type Primitives = {
  string: string;
  number: number;
  integer: number;
  boolean: boolean;
  null: null;
  bigint: bigint;
  undefined: undefined;
  any: any;
  unknown: unknown;
  never: never;
};
type ValueForType<S, T> =
  T extends keyof Primitives ? Primitives[T]
  : T extends "object" ? ObjectValue<S>
  : T extends "array" ? ArrayValue<S>
  : T extends readonly (infer Choice)[] ? ValueForType<S, Choice>
  : unknown;

type AllOf<Branches> = Branches extends readonly [infer First, ...infer Rest]
  ? SchemaValue<First> & AllOf<Rest> : unknown;

// Builder schemas may carry the value as a private optional symbol on a keyword map.
// Read that type structurally, without importing the builder or its unique symbol.
type BuilderValue<S> = string extends keyof S
  ? [Extract<keyof S, symbol>] extends [never] ? unknown : Required<S>[Extract<keyof S, symbol>]
  : unknown;

type SchemaValue<S> =
  S extends false ? never
  : S extends { "~unsafe": infer Value } ? Value
  : S extends { static: infer Value } ? Value
  : S extends { const: infer Value } ? Value
  : S extends { enum: readonly (infer Value)[] } ? Value
  : S extends { anyOf: readonly (infer Branch)[] } | { oneOf: readonly (infer Branch)[] } ? SchemaValue<Branch>
  : S extends { allOf: infer Branches } ? AllOf<Branches>
  : S extends { "~kind": "Tuple" | "Array" } ? ArrayValue<S>
  : S extends { "~kind": "Object" | "Record" } ? ObjectValue<S>
  : S extends { "~kind": infer Kind extends string } ? ValueForType<S, Lowercase<Kind>>
  : S extends { type: infer T } ? ValueForType<S, T>
  : S extends { properties: unknown } | { patternProperties: unknown } ? ObjectValue<S>
  : BuilderValue<S>;

// Defer the any check until the concrete parameter schema is known.
type IsAny<T> = boolean extends (T extends never ? true : false) ? true : false;
export type AgentToolParams<Schema> = IsAny<Schema> extends true ? any : SchemaValue<Schema>;

export interface AgentToolResult<Details = JsonValue | undefined> {
  content: (TextContent | ImageContent)[];
  details: Details;
  structuredContent?: JsonValue;
  usage?: Usage;
  isError?: boolean;
  terminate?: boolean;
}

export type AgentToolUpdateCallback<Details = any> = (partialResult: AgentToolResult<Details>) => void;

export interface AgentTool<Schema extends object = object, Details = any> extends Tool<Schema> {
  label: string;
  outputSchema?: object;
  executionMode?: ToolExecutionMode;
  replay?: "never" | "safe";
  prepareArguments?: (args: unknown) => AgentToolParams<Schema>;
  execute: (
    toolCallId: string, params: AgentToolParams<Schema>, signal?: AbortSignal,
    onUpdate?: AgentToolUpdateCallback<Details>
  ) => Promise<AgentToolResult<Details>>;
}

export interface AgentToolCallOutcome {
  toolCall: AgentToolCall;
  result: AgentToolResult<any>;
  isError: boolean;
  durationMs?: number;
}

export interface AgentContext {
  messages: AgentMessage[];
  tools?: AgentTool<any>[];
}

export interface BeforeToolCallContext {
  assistantMessage: AssistantMessage;
  toolCall: AgentToolCall;
  args: unknown;
  context: AgentContext;
}

export interface BeforeToolCallResult {
  block?: boolean;
  reason?: string;
  terminate?: boolean;
}

export interface AfterToolCallContext extends BeforeToolCallContext {
  result: AgentToolResult<any>;
  isError: boolean;
}

export interface AfterToolCallResult extends Partial<AgentToolResult<unknown>> {}

export type ToolCallHooks = {
  beforeToolCall?: (context: BeforeToolCallContext, signal?: AbortSignal) => Promise<BeforeToolCallResult | undefined>;
  afterToolCall?: (context: AfterToolCallContext, signal?: AbortSignal) => Promise<AfterToolCallResult | undefined>;
  missingToolError?: (toolCall: AgentToolCall) => string | undefined;
};

export interface RunToolCallOptions extends ToolCallHooks {
  tools: readonly AgentTool<any>[];
  assistantMessage: AssistantMessage;
  context: AgentContext;
  signal?: AbortSignal;
  onUpdate?: (partialResult: AgentToolResult<any>) => void | Promise<void>;
}

export interface AgentTurnContext {
  message: AssistantMessage;
  toolResults: ToolResultMessage[];
  context: AgentContext;
  newMessages: AgentMessage[];
}

export type AgentTurnDecision = { action: "continue" } | { action: "end" };
export type FinishTurn = (
  turn: AgentTurnContext, signal?: AbortSignal
) => AgentTurnDecision | void | Promise<AgentTurnDecision | undefined> | Promise<void>;

export interface AgentLoopTurnUpdate {
  context?: AgentContext;
  messages?: AgentMessage[];
  model?: Model;
  thinkingLevel?: ThinkingLevel;
}

export interface PrepareRequestContext {
  context: AgentContext;
  model: Model;
  thinkingLevel: ThinkingLevel;
}

export type AgentRequestUpdate = Omit<AgentLoopTurnUpdate, "messages">;
export type PrepareRequest = (
  request: PrepareRequestContext, signal?: AbortSignal
) => AgentRequestUpdate | void | Promise<AgentRequestUpdate | undefined> | Promise<void>;

export interface PrepareNextTurnContext extends AgentTurnContext {}
type NextTurnResult = AgentLoopTurnUpdate | undefined | Promise<AgentLoopTurnUpdate | undefined>;

interface LoopHooks extends ToolCallHooks {
  transformContext?: (messages: AgentMessage[], signal?: AbortSignal) => Promise<AgentMessage[]>;
  getApiKey?: (provider: string) => Promise<string | undefined> | string | undefined;
  prepareRequest?: PrepareRequest;
  finishTurn?: FinishTurn;
}

export interface AgentLoopConfig extends SimpleStreamOptions, LoopHooks {
  model: Model;
  convertToLlm: (messages: AgentMessage[]) => Message[] | Promise<Message[]>;
  prepareNextTurn?: (context: PrepareNextTurnContext) => NextTurnResult;
  getSteeringMessages?: () => Promise<AgentMessage[]>;
  getFollowUpMessages?: () => Promise<AgentMessage[]>;
  toolExecution?: ToolExecutionMode;
}

export interface AgentState {
  readonly systemPrompt: string;
  model: Model;
  thinkingLevel: ThinkingLevel;
  tools: AgentTool<any>[];
  messages: AgentMessage[];
  readonly isStreaming: boolean;
  readonly streamingMessage?: AgentMessage;
  readonly pendingToolCalls: ReadonlySet<string>;
  readonly errorMessage?: string;
}

export type AgentInitialState = Partial<Pick<AgentState, "systemPrompt" | "model" | "thinkingLevel" | "tools" | "messages">>;

export interface AgentOptions extends LoopHooks, Pick<SimpleStreamOptions,
  "onPayload" | "onResponse" | "onProviderStreamEvent" | "sessionId" | "thinkingBudgets" |
  "transport" | "maxRetryDelayMs" | "identity"
> {
  initialState?: AgentInitialState;
  /** Omission requires a previously installed default stream function. */
  streamFn?: StreamFn;
  convertToLlm?: AgentLoopConfig["convertToLlm"];
  prepareNextTurn?: (signal?: AbortSignal) => NextTurnResult;
  prepareNextTurnWithContext?: (context: PrepareNextTurnContext, signal?: AbortSignal) => NextTurnResult;
  steeringMode?: QueueMode;
  followUpMode?: QueueMode;
  toolExecution?: ToolExecutionMode;
}

interface ToolEvent {
  toolCallId: string;
  toolName: string;
}

export type AgentEvent =
  | { type: "agent_start" }
  | { type: "agent_end"; messages: AgentMessage[] }
  | { type: "turn_start" }
  | { type: "turn_end"; message: AgentMessage; toolResults: ToolResultMessage[] }
  | { type: "message_start"; message: AgentMessage }
  | { type: "message_update"; message: AgentMessage; assistantMessageEvent: AssistantMessageEvent }
  | { type: "message_end"; message: AgentMessage }
  | (ToolEvent & { type: "tool_execution_start"; args: JsonObject })
  | (ToolEvent & { type: "tool_execution_update"; args: JsonObject; partialResult: AgentToolResult<any> })
  | (ToolEvent & { type: "tool_execution_end"; result: AgentToolResult<any>; isError: boolean; durationMs?: number });

export type AgentEventSink = (event: AgentEvent) => Promise<void> | void;
