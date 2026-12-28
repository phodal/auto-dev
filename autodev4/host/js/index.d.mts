import type {
  AgentEvent, AgentEventSink, AgentMessage, AgentOptions, AgentTool, AgentToolParams,
  AgentToolResult, ClientIdentity, JsonObject, Model, SimpleStreamOptions, StreamFn, Tool, TranscriptContext,
} from "../../agent/js/index.mjs";

type Awaitable<T> = T | Promise<T>;

export interface ExecutionBinding {
  readonly principal: string;
  readonly sessionId: string;
  readonly target: string;
  readonly cwd: string;
}

export type Effect = "read" | "write" | "process";

export interface PluginModelKey {
  readonly provider: string;
  readonly id: string;
}

export interface PluginGrant {
  id: string;
  tools?: Readonly<Record<string, Effect>>;
  observeEvents?: boolean;
  interceptTools?: readonly string[];
  commands?: readonly string[];
  virtualModels?: readonly PluginModelKey[];
}

export interface AuthorizationRequest {
  binding: ExecutionBinding;
  attemptId: string;
  callId: string;
  toolName: string;
  /** The registered plugin id and version joined by "@". */
  version: `${string}@${string}`;
  effect: Effect;
  arguments: JsonObject;
}

// The JSON bridge also accepts content-only results when details are not required.
type ExtensionResult<Details> = undefined extends Details
  ? Omit<AgentToolResult<Details>, "details"> & { details?: Details }
  : AgentToolResult<Details>;

export interface ExtensionTool<Schema extends object = object, Details = unknown>
  extends Pick<AgentTool<Schema, Details>,
    "name" | "parameters" | "constrainedSampling" | "executionMode" | "prepareArguments"> {
  label?: string;
  description?: string;
  /** Defaults to read. The grant must match the declared effect exactly. */
  effect?: Effect;
  execute: (
    toolCallId: string, params: AgentToolParams<Schema>, signal: AbortSignal,
    update: (partial: ExtensionResult<Details>) => void, binding: ExecutionBinding
  ) => Awaitable<ExtensionResult<Details>>;
}

/** Frozen per-invocation context. Commands never receive a live session object. */
export interface CommandCallContext extends ExecutionBinding {
  readonly attemptId: string;
  readonly signal: AbortSignal;
}

/** Frozen per-event context. `signal` is this attempt AbortSignal, not a later prompt. */
export interface EventCallContext extends ExecutionBinding {
  readonly signal: AbortSignal;
}

export interface ExtensionCommand {
  description?: string;
  handler: (args: string, ctx: CommandCallContext) => Awaitable<string | void>;
}

/** Route input without messages, endpoints, headers or credentials. `signal` is not part of JSON. */
export interface PluginRouteRequest {
  readonly model: PluginModelKey;
  readonly thinkingLevel: string;
  readonly previous?: { readonly model: PluginModelKey };
  readonly targets: readonly PluginModelKey[];
  readonly signal: AbortSignal;
}

export interface PluginRouteChoice {
  model: PluginModelKey;
  thinkingLevel?: string;
}

export interface VirtualModelRegistration {
  provider: string;
  id: string;
  route: (request: PluginRouteRequest) => Awaitable<PluginRouteChoice>;
}

export interface CommandDescriptor {
  readonly name: string;
  readonly description: string;
  readonly pluginId: string;
  readonly version: string;
}

// A plain void callback would also accept async functions. Cleanup is never awaited.
export type ExtensionDisposer = () => void | undefined;

export interface ToolCallEvent {
  type: "tool_call";
  readonly toolName: string;
  readonly toolCallId: string;
  input: JsonObject;
}

export type ToolCallDecision = { block?: boolean; reason?: string; terminate?: boolean };
export type ToolResultEvent = Omit<ToolCallEvent, "type"> & Omit<ExtensionResult<unknown>, "terminate"> & {
  type: "tool_result"; isError: boolean;
};
export type ToolResultPatch = Partial<Omit<AgentToolResult<unknown>, "terminate">>;

export interface Subscribe {
  (name: "tool_call", handler: (
    event: ToolCallEvent, context: EventCallContext
  ) => Awaitable<ToolCallDecision | void>): () => void;
  (name: "tool_result", handler: (
    event: ToolResultEvent, context: EventCallContext
  ) => Awaitable<ToolResultPatch | void>): () => void;
  <Name extends AgentEvent["type"]>(
    name: Name,
    handler: (event: Extract<AgentEvent, { type: Name }>, context: EventCallContext) => Awaitable<void>
  ): () => void;
}

/** Registration is open only until the factory settles. */
export interface ExtensionAPI {
  readonly binding: ExecutionBinding;
  readonly registerTool: <const Schema extends object, Details = unknown>(
    tool: ExtensionTool<Schema, Details>
  ) => void;
  readonly registerCommand: (name: string, command: ExtensionCommand) => void;
  readonly registerVirtualModel: (model: VirtualModelRegistration) => void;
  readonly on: Subscribe;
  /** Runs synchronously in reverse registration order, including on rollback. */
  readonly onDispose: (handler: ExtensionDisposer) => void;
}

export type ExtensionFactory = (api: ExtensionAPI) => Awaitable<void | ExtensionDisposer>;
export type ExtensionPath = string | URL;
export type ExtensionImporter = (source: ExtensionPath) => Awaitable<{ default: ExtensionFactory }>;

export declare function createExtensionImporter(
  importer: ExtensionImporter
): (source: ExtensionPath, api: ExtensionAPI) => Promise<void>;
/** Load a trusted local .js or .mjs ES module. Relative paths resolve against cwd when it is given. */
export declare function loadExtensionModule(path: ExtensionPath, api: ExtensionAPI, cwd?: string): Promise<void>;

interface PluginIdentity {
  id: string;
  version: string;
}

export type ExtensionSource = PluginIdentity & (
  | { path: ExtensionPath; factory?: never }
  | { factory: ExtensionFactory; path?: never }
);

export interface PluginDescriptor extends PluginIdentity {
  format: "bundled" | "js_module";
}

export interface PluginHandle {
  /** Returns false if this installation was already retired or replaced. */
  dispose(): Promise<boolean>;
}

export interface PromptResult {
  attemptId: string;
  aborted: boolean;
  messages: AgentMessage[];
}

interface HostOptions {
  principal: string;
  target: string;
  cwd: string;
  sessionId?: string;
  systemPrompt?: string;
  modelOptions?: JsonObject;
  pluginGrants?: readonly PluginGrant[];
  importer?: ExtensionImporter;
  /** Only true permits execution. Without a callback only reads are allowed. */
  authorize?: (request: AuthorizationRequest) => Awaitable<boolean>;
}

// The bridge passes the caller's model through without filling in catalog metadata.
type HostModel = Pick<Model, "id" | "provider" | "api"> & Partial<Model>;
type StreamOptions = SimpleStreamOptions & { signal: AbortSignal; identity: ClientIdentity };
type HostStreamFn<M extends HostModel = Model> = (
  model: M, context: TranscriptContext, options: StreamOptions
) => ReturnType<StreamFn>;

/** Physical chat target. Stream, credentials and options stay on this entry. */
export interface HostModelTarget<M extends HostModel = Model> {
  model: M;
  streamFn: HostStreamFn<M>;
  modelOptions?: JsonObject;
  getApiKey?: AgentOptions["getApiKey"];
}

export type ExtensionHostOptions<M extends HostModel = Model> = HostOptions & {
  /** Explicit physical targets for a pi-virtual startup model. Default is unused. */
  modelTargets?: readonly HostModelTarget[];
} & (
  | {
      model: HostModel;
      streamFn?: never;
      getApiKey?: AgentOptions["getApiKey"];
      identity?: never;
    }
  | {
      model: M;
      streamFn: HostStreamFn<M>;
      getApiKey?: AgentOptions["getApiKey"];
      identity?: ClientIdentity;
    }
);

export declare class ExtensionHost<M extends HostModel = Model> {
  constructor(options: ExtensionHostOptions<M>);
  readonly sessionId: string;
  readonly attemptId: string | null;
  readonly lastPluginError: string | null;
  readonly plugins: readonly PluginDescriptor[];
  readonly tools: readonly Tool<JsonObject>[];
  readonly commands: readonly CommandDescriptor[];

  /** A successful reload replaces the whole set after the active attempt settles. */
  reload(sources: readonly ExtensionSource[]): Promise<PluginHandle>;
  subscribe(handler: AgentEventSink): () => void;
  prompt(text: string): Promise<PromptResult>;
  /** Explicit host call only. Prompt text and the model never dispatch commands. */
  invokeCommand(name: string, args?: string): Promise<string>;
  stop(attemptId: string): Promise<boolean>;
  steer(attemptId: string, text: string): Promise<boolean>;
  followUp(attemptId: string, text: string): Promise<boolean>;
  /** Close only after the active attempt has settled. */
  close(): void;
}
