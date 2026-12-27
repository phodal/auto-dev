import type {
  AgentMessage, AgentToolParams, AgentToolResult, AssistantMessage, AssistantMessageEvent,
  AssistantMessageSource, ImageContent, JsonObject, JsonValue, Model, SimpleStreamOptions, StreamFn,
  TextContent, ThinkingLevel, ToolExecutionMode, TranscriptContext, Usage,
} from "../../agent/js/index.mjs";

type Awaitable<T> = T | Promise<T>;

export type ExtensionMode = "tui" | "rpc" | "json" | "print";
export type ToolExposure = "direct" | "model-only" | "codemode" | "deferred" | "hidden";
export type McpExposure = "codemode" | "deferred" | "direct" | "hidden";
export type InputSource = "interactive" | "rpc" | "extension";
export type ModelSelectSource = "set" | "cycle" | "restore";
export type CacheWarmingAction = "warm" | "skip" | "stop";
export type ExtensionDisposer = () => void | undefined;

export interface SourceInfo {
  path: string; source: string; scope: "user" | "project" | "temporary";
  origin: "package" | "top-level"; baseDir?: string;
}
export interface ContextUsage { tokens: number | null; contextWindow: number; percent: number | null }
export interface SessionEntry { type: string; id?: string; parentId?: string | null; timestamp?: string; [key: string]: JsonValue | undefined }
export interface SessionHeader { type: string; version: number; id: string; timestamp: string; cwd: string }
export interface SessionTreeNode { entry: SessionEntry; children: SessionTreeNode[]; label?: string; labelTimestamp?: string }
export interface SessionProjection {
  messages: AgentMessage[]; thinkingLevel: ThinkingLevel; model: Model | null; entries: SessionEntry[];
}
export interface SystemPromptOptions {
  cwd: string; model: Model | undefined; selectedTools: string[]; hiddenTools: string[];
  toolSnippets: Record<string, string>; toolGuidelines: Record<string, string[]>;
  promptGuidelines: string[]; sections: Record<string, unknown>;
  customPrompt?: string; appendSystemPrompt?: string; contextFiles?: unknown[]; skills?: unknown[];
}

export interface ReadonlySessionManager {
  getCwd(): string; getSessionDir(): string; getSessionId(): string;
  getSessionFile(): string | undefined; getLeafId(): string | null;
  getLeafEntry(): SessionEntry | undefined; getEntry(id: string): SessionEntry | undefined;
  getLabel(id: string): string | undefined; getBranch(fromId?: string): SessionEntry[];
  buildContextEntries(): SessionEntry[]; buildSessionProjection(): SessionProjection;
  getHeader(): SessionHeader; getEntries(): SessionEntry[]; getTree(): SessionTreeNode[];
  getSessionName(): string | undefined;
}

export type ModelType = "chat" | "image" | "classifier";
export type CatalogEntry = Model | ImageModel | ClassifierModel;
export interface ModelsStoreEntry {
  models: readonly CatalogEntry[];
  lastModified?: number; checkedAt?: number; etag?: string; source?: string;
}
export interface ModelsStore {
  read(providerId: string, options?: { signal?: AbortSignal }): Promise<ModelsStoreEntry | undefined>;
  write(providerId: string, entry: ModelsStoreEntry, options?: { signal?: AbortSignal }): Promise<void>;
  delete(providerId: string, options?: { signal?: AbortSignal }): Promise<void>;
}
export interface ModelsPublication {
  persist?: ModelsStoreEntry | null;
  update?: () => void;
}
export type RefreshModelsCredential =
  | { type: "api_key"; key?: string; env?: Record<string, string> }
  | { type: "oauth"; access: string; refresh: string; expires: number };
/** Refresh callbacks see stored catalogs, publish, allowNetwork and signal. Controllers stay internal. */
export interface RefreshModelsContext {
  credential?: RefreshModelsCredential;
  stored?: Readonly<ModelsStoreEntry>;
  publish(publication: ModelsPublication): Promise<boolean>;
  allowNetwork: boolean;
  signal: AbortSignal;
  baseUrl?: string;
}
export interface ImageModel {
  type: "image"; id: string; name: string; api: string; provider: string; baseUrl: string;
  input: ("text" | "image")[]; output: ("text" | "image")[]; cost: Model["cost"];
}
export interface ClassifierModel {
  type: "classifier"; id: string; name: string; api: string; provider: string; baseUrl: string;
  input: ("text" | "image")[]; contextWindow: number; cost: Model["cost"];
}
type CatalogModel<T extends ModelType> =
  T extends "chat" ? Omit<Model, "headers"> : T extends "image" ? ImageModel : ClassifierModel;
export interface ImagesContext { input: (TextContent | ImageContent)[] }
export type ClassifierQuestion =
  | { type: "choice"; instructions: string; criteria: Record<string, string> }
  | { type: "score"; instructions: string; criteria: string[] }
  | { type: "bool"; instructions: string; criteria: { true: string; false: string } };
export interface ClassifierContext { state: JsonObject; images?: ImageContent[]; questions: Record<string, ClassifierQuestion> }
export interface ClassifierResult {
  api?: string; provider?: string; model?: string; timestamp?: number;
  answers: Record<string, JsonObject>; stopReason: "stop" | "error" | "aborted"; errorMessage?: string; usage?: Usage;
}
export interface AssistantImages {
  api?: string; provider?: string; model?: string; timestamp?: number;
  output: (TextContent | ImageContent)[]; stopReason: "stop" | "error" | "aborted"; errorMessage?: string; usage?: Usage;
}
/** Request options for tools and scripts. Host credentials stay on the runtime. */
export interface ModelCallOptions { signal?: AbortSignal; sessionId?: string; timeoutMs?: number; maxRetries?: number }
export interface ClassifyOptions extends ModelCallOptions { temperature?: number }
export interface GenerateImagesOptions extends ModelCallOptions {
  aspectRatio?: string; size?: string; metadata?: Record<string, unknown>;
}

export interface ModelRegistry {
  find(provider: string, id: string): Model | undefined;
  getAll(): Model[]; getAvailable(): Model[];
  getModelsOfType<T extends ModelType>(type: T, provider?: string): CatalogModel<T>[];
  getModelOfType<T extends ModelType>(type: T, provider: string, id: string): CatalogModel<T> | undefined;
  getAvailableOfType<T extends ModelType>(
    type: T, provider?: string, options?: { signal?: AbortSignal },
  ): Promise<CatalogModel<T>[]>;
  classify(model: ClassifierModel, context: ClassifierContext, options?: ClassifyOptions): Promise<ClassifierResult>;
  generateImages(model: ImageModel, context: ImagesContext, options?: GenerateImagesOptions): Promise<AssistantImages>;
  stream: StreamFn; streamSimple: StreamFn;
  complete(model: Model, context: TranscriptContext, options?: SimpleStreamOptions): Promise<AssistantMessage>;
}

/** Host-supplied dialogs. Methods are optional because the SDK forwards the host object as-is. */
export interface ExtensionUIContext {
  select?(title: string, options: string[], opts?: { signal?: AbortSignal; timeout?: number }): Promise<string | undefined>;
  confirm?(title: string, message: string, opts?: { signal?: AbortSignal; timeout?: number }): Promise<boolean>;
  input?(title: string, placeholder?: string, opts?: { signal?: AbortSignal; timeout?: number }): Promise<string | undefined>;
  notify?(message: string, type?: "info" | "warning" | "error"): void;
}

/** Bound session context. ui/hasUI/mode appear after bindExtensions(); command actions need a host binding. */
export interface ExtensionContext {
  cwd: string; sessionManager: ReadonlySessionManager; modelRegistry: ModelRegistry;
  readonly model: Model | undefined; readonly thinkingLevel: ThinkingLevel;
  readonly scopedModels: readonly { model: Model; thinkingLevel?: ThinkingLevel }[];
  getSystemPrompt(): string; getSystemPromptOptions(): SystemPromptOptions;
  isIdle(): boolean; hasPendingMessages(): boolean; getContextUsage(): ContextUsage | undefined;
  abort(): void; waitForIdle(): Promise<void>; reload(): Promise<void>;
  navigateTree(targetId: string, options?: {
    summarize?: boolean; customInstructions?: string; replaceInstructions?: boolean; label?: string;
  }): Promise<{ cancelled: boolean }>;
  ui?: ExtensionUIContext; hasUI?: boolean; mode?: ExtensionMode;
}

export interface ExtensionCommandContext extends ExtensionContext {
  newSession?(options?: {
    parentSession?: string; setup?: (sessionManager: unknown) => Promise<void>;
    withSession?: (ctx: ReplacedSessionContext) => Promise<void>;
  }): Promise<{ cancelled: boolean }>;
  fork?(entryId: string, options?: {
    position?: "before" | "at"; withSession?: (ctx: ReplacedSessionContext) => Promise<void>;
  }): Promise<{ cancelled: boolean; selectedText?: string }>;
  switchSession?(sessionPath: string, options?: {
    withSession?: (ctx: ReplacedSessionContext) => Promise<void>;
  }): Promise<{ cancelled: boolean }>;
}

export interface ReplacedSessionContext extends ExtensionCommandContext {
  sendMessage(message: CustomMessageInput, options?: SendMessageOptions): Promise<void>;
  sendUserMessage(content: string | (TextContent | ImageContent)[], options?: SendUserMessageOptions): Promise<void>;
}

/** Options for {@link ExtensionToolContext.executeTool}. */
export interface ExecuteToolOptions {
  /** Defaults to the calling tool's signal. */
  signal?: AbortSignal;
  /** Receives partial results of the nested tool, in addition to tool_execution_update events. */
  onUpdate?: (partial: AgentToolResult) => void;
}

/** Tool handlers can inspect the current session. Host methods own transcript writes. */
export interface ExtensionToolContext {
  cwd: string; sessionManager: ReadonlySessionManager; model: Model | undefined; thinkingLevel: ThinkingLevel;
  readonly modelRegistry: ModelRegistry;
  getSystemPrompt(): string; getContextUsage(): ContextUsage | undefined;
  signal: AbortSignal | undefined; readonly tools: readonly ToolInfo[];
  executeTool(name: string, args: unknown, options?: ExecuteToolOptions): Promise<{
    toolCall: unknown; result: AgentToolResult; isError: boolean;
  }>;
}

export interface ToolDefinition<Schema extends object = object, Details = unknown> {
  name: string; parameters: Schema;
  execute: (
    toolCallId: string, params: AgentToolParams<Schema>, signal: AbortSignal | undefined,
    onUpdate: ((partial: AgentToolResult<Details>) => void) | undefined, ctx: ExtensionToolContext
  ) => Awaitable<AgentToolResult<Details>>;
  label?: string; description?: string; promptSnippet?: string; promptGuidelines?: string[];
  constrainedSampling?: false | { type: "json_schema"; strict: "prefer" | "require" }
    | { type: "grammar"; variants: Partial<Record<"openai_lark" | "openai_regex", string>> };
  prepareArguments?: (args: unknown) => AgentToolParams<Schema>;
  outputSchema?: object; exposure?: ToolExposure; defaultActive?: boolean; executionMode?: ToolExecutionMode;
}

export interface RegisteredTool { definition: ToolDefinition; sourceInfo: SourceInfo }
export interface RegisteredCommand {
  name: string; sourceInfo: SourceInfo; description?: string;
  handler: (args: string, ctx: ExtensionCommandContext) => Awaitable<void>;
  getArgumentCompletions?: (argumentPrefix: string) => unknown;
}
export interface ExtensionFlag {
  name: string; extensionPath: string; description?: string; type: "boolean" | "string"; default?: boolean | string;
}
export type FlagOptions =
  | { description?: string; type: "boolean"; default?: boolean }
  | { description?: string; type: "string"; default?: string };

export interface CustomMessageInput<T = unknown> {
  customType: string; content: string | (TextContent | ImageContent)[]; display: boolean; details?: T;
}
export interface SendMessageOptions { triggerTurn?: boolean; deliverAs?: "steer" | "followUp" | "nextTurn" }
export interface SendUserMessageOptions { deliverAs?: "steer" | "followUp"; expandPromptTemplates?: boolean }
export interface UsageRecord { kind: string; provider: string; model: string; usage: Usage; note?: string }
import type { ExecOptions, ExecResult } from "./exec.mjs";
export type { ExecOptions, ExecResult } from "./exec.mjs";
export type ExecCommand = (
  command: string, args: string[], cwd: string, options?: ExecOptions,
) => Promise<ExecResult>;
export type ExecCapability = ExecCommand | { execCommand: ExecCommand };
export interface ToolInfo {
  name: string; description?: string; parameters: object; exposure: ToolExposure;
  sourceInfo: SourceInfo; promptGuidelines?: string[];
}

/** Group of related tools, such as one MCP server namespace. */
export interface ToolNamespace {
  name: string; aliases?: readonly string[]; description?: string; instructions?: string;
}
export interface PendingNamespace { namespace: ToolNamespace; ready: Promise<void> }

export interface McpOAuthConfig {
  clientId?: string; clientSecret?: string; callbackPort?: number; callbackUrl?: string;
  scope?: string; clientName?: string; clientRegistration?: "auto" | "dcr" | "cimd";
  authServerMetadataUrl?: string;
}
interface McpServerFields {
  description?: string; enabled?: boolean; timeout?: number; protocol?: "auto" | "2026-07-28";
  exposure?: McpExposure; toolExposure?: Record<string, McpExposure>;
}
export interface McpStdioServerConfig extends McpServerFields {
  type?: "stdio"; command: string; args?: string[]; env?: Record<string, string>; cwd?: string;
}
export interface McpHttpServerConfig extends McpServerFields {
  type?: "http" | "streamable-http"; url: string; headers?: Record<string, string>;
  oauth?: McpOAuthConfig; auth?: { provider: string };
}
/** Validated mcpServers entry. Exposure aliases are resolved before storage. */
export type McpServerConfig = McpStdioServerConfig | McpHttpServerConfig;
export interface RegisteredMcpServer { name: string; config: McpServerConfig; extensionPath: string }
export interface McpServerRegistry {
  register(server: RegisteredMcpServer): void;
  unregister(name: string, extensionPath: string): void;
  get(name: string): RegisteredMcpServer | undefined;
  list(): RegisteredMcpServer[];
  setChangeListener(listener: (() => void) | undefined): void;
}
export interface SlashCommandInfo {
  name: string; description?: string; source: "extension" | "prompt" | "skill"; sourceInfo: SourceInfo;
}

export interface ProviderModelConfig {
  type?: ModelType; id: string; name?: string; api?: string; baseUrl?: string; reasoning?: boolean;
  input?: ("text" | "image")[]; output?: ("text" | "image")[]; headers?: Record<string, string>;
  cost?: Model["cost"]; contextWindow?: number; maxTokens?: number;
}
export interface DeferredHandle {
  provider: string; modelId: string; api: string; id: string;
  expiresAt?: number; pollAfterMs?: number; data?: JsonValue;
}
export interface ProviderImagesOptions extends GenerateImagesOptions {
  apiKey?: string; env?: Record<string, string>; headers?: Record<string, string | null>;
}
export interface ProviderClassifyOptions extends ClassifyOptions {
  apiKey?: string; env?: Record<string, string>; headers?: Record<string, string | null>;
}
export type GenerateImagesFn = (
  model: ImageModel, context: ImagesContext, options?: ProviderImagesOptions,
) => Promise<AssistantImages>;
export type ClassifyFn = (
  model: ClassifierModel, context: ClassifierContext, options?: ProviderClassifyOptions,
) => Promise<ClassifierResult>;
export interface ExtensionOAuthConfig {
  name: string; isSubscription?: boolean;
  login(callbacks: {
    onAuth?(info: { url: string }): void; onPrompt?(prompt: { message: string }): Promise<string> | string;
    signal?: AbortSignal;
  }): Promise<{ access: string; refresh: string; expires: number }>;
  refreshToken(credentials: { access: string; refresh: string; expires: number }, signal: AbortSignal):
    Promise<{ access: string; refresh: string; expires: number }>;
  getApiKey(credentials: { access: string; refresh: string; expires: number }): string;
  modifyModels?(models: Model[], credentials: { access: string; refresh: string; expires: number }): Model[];
}
export interface ProviderConfig {
  name?: string; baseUrl?: string; apiKey?: string; api?: string;
  stream?: StreamFn; streamSimple?: StreamFn; headers?: Record<string, string>;
  authHeader?: boolean; models?: ProviderModelConfig[]; oauth?: ExtensionOAuthConfig;
  images?: Record<string, GenerateImagesFn | { generateImages: GenerateImagesFn }>;
  classifiers?: Record<string, ClassifyFn | { classify: ClassifyFn }>;
  generateImages?: GenerateImagesFn; classify?: ClassifyFn;
  modelOverrides?: Record<string, Partial<ProviderModelConfig>>;
  imageModelOverrides?: Record<string, Partial<ProviderModelConfig>>;
  classifierModelOverrides?: Record<string, Partial<ProviderModelConfig>>;
  refreshModels?: (context: RefreshModelsContext) => Promise<ProviderModelConfig[] | void>;
  getDefaultModelId?: () => string | undefined;
}
export interface NativeProvider {
  id: string; name?: string; baseUrl?: string; headers?: Record<string, string | null>;
  stream?: StreamFn; streamSimple?: StreamFn;
  models?: Array<ProviderModelConfig | Model | ImageModel | ClassifierModel>;
  getModels?: () => readonly Model[];
  getAllModels?: () => ReadonlyArray<Model | ImageModel | ClassifierModel>;
  getModelsOfType?: (type: ModelType) => ReadonlyArray<Model | ImageModel | ClassifierModel>;
  generateImages?: GenerateImagesFn; classify?: ClassifyFn;
  images?: Record<string, GenerateImagesFn | { generateImages: GenerateImagesFn }>;
  classifiers?: Record<string, ClassifyFn | { classify: ClassifyFn }>;
  fetchDeferred?: (model: Model, handle: DeferredHandle, options?: SimpleStreamOptions) =>
    AssistantMessageSource | Promise<AssistantMessageSource>;
  cancelDeferred?: (model: Model, handle: DeferredHandle, options?: SimpleStreamOptions) => Promise<void> | void;
  refreshModels?(context: RefreshModelsContext): Promise<void>;
  chatApis?: readonly string[]; imageApis?: readonly string[]; classifierApis?: readonly string[];
  getDefaultModelId?: () => string | undefined;
}
export interface ModelRouteRequest<TState = unknown> {
  model: Model; thinkingLevel: ThinkingLevel; reason: "user" | "continuation" | "retry" | "direct";
  previous?: { model: Model; thinkingLevel?: ThinkingLevel };
  failed?: { model: Model; thinkingLevel?: ThinkingLevel; message: AssistantMessage };
  state?: TState; messages: readonly AgentMessage[]; signal?: AbortSignal;
}
export interface ModelRoute<TState = unknown> { model: Model; thinkingLevel: ThinkingLevel; state?: TState }
export interface ExtensionVirtualModel<TState = unknown> {
  provider: string; id: string; name: string; thinkingLevels?: readonly ThinkingLevel[];
  contextWindow?: number; maxTokens?: number; input?: ("text" | "image")[];
  route(request: ModelRouteRequest<TState>, ctx: ExtensionContext): Awaitable<ModelRoute<TState>>;
}

export interface EventBus {
  emit(channel: string, data: unknown): void;
  on(channel: string, handler: (data: unknown) => Awaitable<void>): () => void;
}

export interface SessionStartEvent { type: "session_start"; reason: "startup" | "reload" | "new" | "resume" | "fork"; previousSessionFile?: string }
export interface SessionInfoChangedEvent { type: "session_info_changed"; name: string | undefined }
export interface SessionBeforeSwitchEvent { type: "session_before_switch"; reason: "new" | "resume"; targetSessionFile?: string }
export interface SessionBeforeForkEvent { type: "session_before_fork"; entryId: string; position: "before" | "at" }
export interface CompactionPreparation {
  firstKeptEntryId: string; messagesToSummarize: AgentMessage[]; turnPrefixMessages: AgentMessage[];
  isSplitTurn: boolean; tokensBefore: number; previousSummary?: string; fileOps: object; settings: object;
}
export interface SessionBeforeCompactEvent {
  type: "session_before_compact"; preparation: CompactionPreparation; branchEntries: SessionEntry[];
  customInstructions?: string; reason: "manual" | "threshold" | "overflow"; willRetry: boolean; signal: AbortSignal | undefined;
}
export interface SessionCompactEvent {
  type: "session_compact"; compactionEntry: SessionEntry | undefined; fromExtension: boolean;
  reason: "manual" | "threshold" | "overflow"; willRetry: boolean;
}
export interface SessionCompactFailedEvent {
  type: "session_compact_failed"; reason: "manual" | "threshold" | "overflow";
  errorMessage?: string; aborted: boolean; willRetry: boolean; fromExtension: boolean;
}
export interface SessionShutdownEvent { type: "session_shutdown"; reason: "quit" | "reload" | "new" | "resume" | "fork"; targetSessionFile?: string }
/** Snapshot after a later register or unregister. Load-time servers are read on session_start. */
export interface McpServersChangeEvent { type: "mcp_servers_change"; servers: RegisteredMcpServer[] }
export interface TreePreparation {
  targetId: string; oldLeafId: string | null; commonAncestorId: string | null; entriesToSummarize: SessionEntry[];
  userWantsSummary: boolean; customInstructions?: string; replaceInstructions: boolean; label?: string;
}
export interface SessionBeforeTreeEvent { type: "session_before_tree"; preparation: TreePreparation; signal: AbortSignal | undefined }
export interface SessionTreeEvent { type: "session_tree"; newLeafId: string | null; oldLeafId: string | null; summaryEntry?: unknown; fromExtension?: boolean }
export interface ContextEvent { type: "context"; messages: AgentMessage[] }
export interface ContextWithSystemEvent { type: "context_with_system"; messages: AgentMessage[] }
export interface CacheWarmingDecisionEvent {
  type: "cache_warming_decision"; warmCost: number; missCost: number; continuationProbability: number; action: CacheWarmingAction;
}
export interface BeforeProviderRequestEvent { type: "before_provider_request"; payload: unknown }
export interface BeforeProviderHeadersEvent { type: "before_provider_headers"; headers: Record<string, string | null> }
export interface AfterProviderResponseEvent { type: "after_provider_response"; status: number; headers: Record<string, string> }
export interface ProviderStreamEvent { type: "provider_stream_event"; provider: string; api: string; model: string; data: unknown }
export interface BeforeAgentStartEvent {
  type: "before_agent_start"; systemPrompt: string; systemPromptOptions: SystemPromptOptions;
  messageType?: "user" | "custom"; prompt?: string; images?: ImageContent[]; message?: AgentMessage;
}
export interface AgentStartEvent { type: "agent_start" }
export interface AgentEndEvent { type: "agent_end"; messages: AgentMessage[]; willRetry?: boolean }
export interface BoundaryContext {
  contextEntries: SessionEntry[]; contextMessages: AgentMessage[]; llmMessages: AgentMessage[];
  pendingMessages: AgentMessage[]; canContinue: boolean;
}
export interface BoundaryState { entries: unknown[]; continue: boolean; context: BoundaryContext; outcome: "completed" | "aborted" | "error" }
export interface AgentBeforeSettleEvent extends BoundaryState { type: "agent_before_settle" }
export interface AgentSettledEvent { type: "agent_settled"; aborted: boolean }
export interface TurnStartEvent { type: "turn_start" }
export interface TurnEndEvent extends BoundaryState {
  type: "turn_end"; turnIndex: number; message: AgentMessage; toolResults: AgentMessage[];
  messageEntryId: string; toolResultEntryIds: string[];
}
export interface MessageStartEvent { type: "message_start"; message: AgentMessage }
export interface MessageUpdateEvent { type: "message_update"; message: AgentMessage; assistantMessageEvent: AssistantMessageEvent }
export interface MessageEndEvent { type: "message_end"; message: AgentMessage }
export interface ToolExecutionStartEvent { type: "tool_execution_start"; toolCallId: string; toolName: string; args: JsonObject; parentToolCallId?: string }
export interface ToolExecutionUpdateEvent {
  type: "tool_execution_update"; toolCallId: string; toolName: string; args: JsonObject;
  partialResult: AgentToolResult; parentToolCallId?: string;
}
export interface ToolExecutionEndEvent {
  type: "tool_execution_end"; toolCallId: string; toolName: string; result: AgentToolResult;
  isError: boolean; durationMs?: number; parentToolCallId?: string;
}
export interface ModelSelectEvent { type: "model_select"; model: Model; previousModel: Model | undefined; source: ModelSelectSource }
export interface ThinkingLevelSelectEvent { type: "thinking_level_select"; level: ThinkingLevel; previousLevel: ThinkingLevel }
export interface ToolCallEvent { type: "tool_call"; toolCallId: string; toolName: string; input: JsonObject; parentToolCallId?: string }
export interface ToolResultEvent {
  type: "tool_result"; toolCallId: string; toolName: string; input: JsonObject;
  content: (TextContent | ImageContent)[]; details?: unknown; structuredContent?: JsonValue;
  isError: boolean; usage?: Usage; parentToolCallId?: string;
}
export interface UserBashEvent { type: "user_bash"; command: string; excludeFromContext: boolean; cwd: string }
export interface InputEvent { type: "input"; text: string; images?: ImageContent[]; source: InputSource; streamingBehavior?: "steer" | "followUp" }

export interface ContextEventResult { messages?: AgentMessage[] }
export interface ToolCallEventResult { block?: boolean; reason?: string; terminate?: boolean }
export interface ToolResultEventResult {
  content?: (TextContent | ImageContent)[]; details?: unknown; structuredContent?: JsonValue; isError?: boolean; usage?: Usage;
}
export interface MessageEndEventResult { message?: AgentMessage }
export interface BeforeAgentStartEventResult {
  message?: Pick<CustomMessageInput, "customType" | "content" | "display" | "details">;
  systemPrompt?: string; systemPromptOptions?: SystemPromptOptions;
}
export interface InputEventResult { action: "continue" | "handled" | "transform"; text?: string; images?: ImageContent[] }
export interface SessionCancelResult { cancel?: boolean }
export interface SessionBeforeCompactResult { cancel?: boolean; compaction?: unknown }
export interface SessionBeforeTreeResult {
  cancel?: boolean; summary?: { summary: string; details?: unknown; usage?: Usage };
  customInstructions?: string; replaceInstructions?: boolean; label?: string;
}
export interface BoundaryResult { entries?: unknown[]; continue?: boolean }
export interface CacheWarmingDecisionEventResult { action?: CacheWarmingAction }
export type UserBashEventResult =
  | { operations: { exec: (...args: unknown[]) => unknown }; result?: never }
  | { operations?: never; result: {
      output: string; exitCode: number | undefined; cancelled: boolean; truncated: boolean;
      fullOutputPath?: string; fullOutputError?: string;
    } };

export type ExtensionHandler<E, R = void> = (event: E, ctx: ExtensionContext) => Awaitable<R>;

export interface Subscribe {
  (event: "project_trust", handler: ProjectTrustHandler): () => void;
  (event: "session_start", handler: ExtensionHandler<SessionStartEvent>): () => void;
  (event: "session_info_changed", handler: ExtensionHandler<SessionInfoChangedEvent>): () => void;
  (event: "session_before_switch", handler: ExtensionHandler<SessionBeforeSwitchEvent, SessionCancelResult>): () => void;
  (event: "session_before_fork", handler: ExtensionHandler<SessionBeforeForkEvent, SessionCancelResult>): () => void;
  (event: "session_before_compact", handler: ExtensionHandler<SessionBeforeCompactEvent, SessionBeforeCompactResult>): () => void;
  (event: "session_compact", handler: ExtensionHandler<SessionCompactEvent>): () => void;
  (event: "session_compact_failed", handler: ExtensionHandler<SessionCompactFailedEvent>): () => void;
  (event: "session_shutdown", handler: ExtensionHandler<SessionShutdownEvent>): () => void;
  (event: "mcp_servers_change", handler: ExtensionHandler<McpServersChangeEvent>): () => void;
  (event: "session_before_tree", handler: ExtensionHandler<SessionBeforeTreeEvent, SessionBeforeTreeResult>): () => void;
  (event: "session_tree", handler: ExtensionHandler<SessionTreeEvent>): () => void;
  (event: "context", handler: ExtensionHandler<ContextEvent, ContextEventResult>): () => void;
  (event: "context_with_system", handler: ExtensionHandler<ContextWithSystemEvent, ContextEventResult>): () => void;
  (event: "cache_warming_decision", handler: ExtensionHandler<CacheWarmingDecisionEvent, CacheWarmingDecisionEventResult>): () => void;
  (event: "before_provider_request", handler: ExtensionHandler<BeforeProviderRequestEvent, unknown>): () => void;
  (event: "before_provider_headers", handler: ExtensionHandler<BeforeProviderHeadersEvent>): () => void;
  (event: "after_provider_response", handler: ExtensionHandler<AfterProviderResponseEvent>): () => void;
  (event: "provider_stream_event", handler: ExtensionHandler<ProviderStreamEvent>): () => void;
  (event: "before_agent_start", handler: ExtensionHandler<BeforeAgentStartEvent, BeforeAgentStartEventResult>): () => void;
  (event: "agent_start", handler: ExtensionHandler<AgentStartEvent>): () => void;
  (event: "agent_end", handler: ExtensionHandler<AgentEndEvent>): () => void;
  (event: "agent_before_settle", handler: ExtensionHandler<AgentBeforeSettleEvent, BoundaryResult>): () => void;
  (event: "agent_settled", handler: ExtensionHandler<AgentSettledEvent>): () => void;
  (event: "turn_start", handler: ExtensionHandler<TurnStartEvent>): () => void;
  (event: "turn_end", handler: ExtensionHandler<TurnEndEvent, BoundaryResult>): () => void;
  (event: "message_start", handler: ExtensionHandler<MessageStartEvent>): () => void;
  (event: "message_update", handler: ExtensionHandler<MessageUpdateEvent>): () => void;
  (event: "message_end", handler: ExtensionHandler<MessageEndEvent, MessageEndEventResult>): () => void;
  (event: "tool_execution_start", handler: ExtensionHandler<ToolExecutionStartEvent>): () => void;
  (event: "tool_execution_update", handler: ExtensionHandler<ToolExecutionUpdateEvent>): () => void;
  (event: "tool_execution_end", handler: ExtensionHandler<ToolExecutionEndEvent>): () => void;
  (event: "model_select", handler: ExtensionHandler<ModelSelectEvent>): () => void;
  (event: "thinking_level_select", handler: ExtensionHandler<ThinkingLevelSelectEvent>): () => void;
  (event: "tool_call", handler: ExtensionHandler<ToolCallEvent, ToolCallEventResult>): () => void;
  (event: "tool_result", handler: ExtensionHandler<ToolResultEvent, ToolResultEventResult>): () => void;
  (event: "user_bash", handler: ExtensionHandler<UserBashEvent, UserBashEventResult | void>): () => void;
  (event: "input", handler: ExtensionHandler<InputEvent, InputEventResult>): () => void;
}

/** Factory API from JsExtensionLoader. Action methods throw until the session binds. Cleanup uses onDispose. */
export interface ExtensionAPI {
  on: Subscribe;
  registerTool<Schema extends object, Details = unknown>(tool: ToolDefinition<Schema, Details>): void;
  registerCommand(name: string, options: Omit<RegisteredCommand, "name" | "sourceInfo">): void;
  registerFlag(name: string, options: FlagOptions): void;
  getFlag(name: string): boolean | string | undefined;
  setFlag(name: string, value: boolean | string): void;
  registerShortcut(shortcut: KeyId, options: {
    description?: string; handler: (ctx: ExtensionContext) => Awaitable<void>;
  }): void;
  registerMessageRenderer<T = unknown>(customType: string, renderer: MessageRenderer<T>): void;
  registerEntryRenderer<T = unknown>(customType: string, renderer: EntryRenderer<T>): void;
  registerToolRenderer(resolver: ToolRendererResolver): void;
  registerMarkdownTransformer(transform: MarkdownTransformer, options?: { messageTypes?: readonly string[] }): void;
  onDispose(handler: ExtensionDisposer): void;
  registerProvider(provider: NativeProvider): void;
  registerProvider(name: string, config: ProviderConfig): void;
  unregisterProvider(name: string): void;
  registerVirtualModel<TState = unknown>(model: ExtensionVirtualModel<TState>): void;
  unregisterVirtualModel(provider: string, id: string): void;
  events: EventBus;
  sendMessage<T = unknown>(message: CustomMessageInput<T>, options?: SendMessageOptions): void;
  sendUserMessage(content: string | (TextContent | ImageContent)[], options?: SendUserMessageOptions): void;
  appendEntry<T = unknown>(customType: string, data?: T): void;
  appendUsage(record: UsageRecord): void;
  setSessionName(name: string): void; getSessionName(): string | undefined;
  setLabel(entryId: string, label: string | undefined): void;
  exec(command: string, args: string[], options?: ExecOptions): Promise<ExecResult>;
  getActiveTools(): string[]; getAllTools(): ToolInfo[]; getSettings(): JsonObject;
  registerPendingNamespace(namespace: ToolNamespace, ready: Promise<unknown>): void;
  getPendingNamespaces(): PendingNamespace[];
  setActiveTools(toolNames: string[]): void; getCommands(): SlashCommandInfo[];
  setModel(model: Model): Promise<boolean>; getThinkingLevel(): ThinkingLevel; setThinkingLevel(level: ThinkingLevel): void;
  registerMcpServer(name: string, config: McpServerConfig): void;
  unregisterMcpServer(name: string): void;
  getMcpServers(): RegisteredMcpServer[];
}

export type ExtensionFactory = (pi: ExtensionAPI) => Awaitable<void>;
export type InlineExtension = ExtensionFactory | {
  factory: ExtensionFactory; name?: string; path?: string; hidden?: boolean; replaceable?: boolean;
};
export type ExtensionImporter = (source: string) => Awaitable<{ default: ExtensionFactory }>;

export interface ResourceSkills { skills: Array<{ name: string }>; diagnostics: object[] }
export interface ResourcePrompts { prompts: Array<{ name: string }>; diagnostics: object[] }
export interface ResourceAgentsFiles { agentsFiles: Array<{ path: string; content: string }> }

export interface NestedResourceLoader {
  reload?: () => Awaitable<unknown>;
  getSkills?: () => ResourceSkills; getPrompts?: () => ResourcePrompts; getAgentsFiles?: () => ResourceAgentsFiles;
  getSystemPrompt?: () => string | undefined; getAppendSystemPrompt?: () => string[];
}
export interface ExtensionLoaderOptions {
  /** Borrow an active runtime. Its owner keeps the flag map and decides when to invalidate it. */
  runtime?: ExtensionRuntime;
  eventBus?: EventBus;
  cwd?: string; paths?: readonly string[]; factories?: readonly InlineExtension[];
  extensionFactories?: readonly InlineExtension[]; importer?: ExtensionImporter;
  activate?: (path: string, api: ExtensionAPI) => Awaitable<void>; resourceLoader?: NestedResourceLoader;
  /** Explicit host exec. Missing capability refuses pi.exec; the loader never imports a default runner. */
  execCommand?: ExecCommand; exec?: ExecCapability;
}

export interface LoadedExtension {
  path: string; resolvedPath: string; sourceInfo: SourceInfo;
  handlers: Map<string, Array<(event: unknown, ctx: ExtensionContext) => unknown>>;
  tools: Map<string, RegisteredTool>; commands: Map<string, RegisteredCommand>; flags: Map<string, ExtensionFlag>;
  shortcuts: Map<string, ExtensionShortcut>; messageRenderers: Map<string, MessageRenderer>;
  entryRenderers?: Map<string, EntryRenderer>;
  hidden?: boolean; replaceable?: boolean;
}
export interface ExtensionError { extensionPath: string; event: string; error: string; stack?: string }

export interface ExtensionRuntime {
  flagValues: Map<string, boolean | string>;
  pendingProviderRegistrations: Array<{ name: string; config: ProviderConfig; extensionPath: string }>;
  pendingNativeProviderRegistrations: Array<{ provider: NativeProvider; extensionPath: string }>;
  pendingVirtualModelRegistrations: Array<{ definition: ExtensionVirtualModel; extensionPath: string }>;
  refreshTools: () => void; reportError: (event: ExtensionError) => void;
  assertActive: () => void; invalidate: (message?: string) => void;
  trackEventBusSubscription: (unsubscribe: () => void) => () => void;
  createContext: () => ExtensionContext;
  sendMessage: ExtensionAPI["sendMessage"]; sendUserMessage: ExtensionAPI["sendUserMessage"];
  appendEntry: ExtensionAPI["appendEntry"]; appendUsage: ExtensionAPI["appendUsage"];
  setSessionName: ExtensionAPI["setSessionName"]; getSessionName: ExtensionAPI["getSessionName"];
  setLabel: ExtensionAPI["setLabel"]; getActiveTools: ExtensionAPI["getActiveTools"];
  getAllTools: ExtensionAPI["getAllTools"]; getSettings: ExtensionAPI["getSettings"];
  setActiveTools: ExtensionAPI["setActiveTools"]; getCommands: ExtensionAPI["getCommands"];
  setModel: ExtensionAPI["setModel"]; getThinkingLevel: ExtensionAPI["getThinkingLevel"];
  setThinkingLevel: ExtensionAPI["setThinkingLevel"];
  execCommand?: ExecCommand; exec?: ExecCapability; cwd?: string;
  registerProvider: (name: string, config: ProviderConfig, extensionPath?: string) => void;
  registerNativeProvider: (provider: NativeProvider, extensionPath?: string) => void;
  unregisterProvider: (name: string) => void;
  registerVirtualModel: (definition: ExtensionVirtualModel, extensionPath?: string) => void;
  unregisterVirtualModel: (provider: string, id: string) => void;
  mcpServers: McpServerRegistry;
  pendingNamespaces: Map<string, PendingNamespace>;
}

export interface LoadExtensionsResult {
  extensions: LoadedExtension[];
  errors: Array<{ path: string; error: string }>;
  warnings?: Array<{ path: string; warning: string }>;
  runtime: ExtensionRuntime;
}
export interface ExtensionResourceLoader {
  getExtensions(): LoadExtensionsResult;
  getSkills(): ResourceSkills; getPrompts(): ResourcePrompts; getAgentsFiles(): ResourceAgentsFiles;
  getSystemPrompt(): string | undefined; getAppendSystemPrompt(): string[];
  reload(): Promise<void>; dispose(): Promise<void>;
}

export declare function createExtensionRuntime(): ExtensionRuntime;
export declare function loadExtensionFromFactory(
  factory: InlineExtension, options?: ExtensionLoaderOptions & { runtime?: ExtensionRuntime; extensionPath?: string },
): Promise<LoadedExtension>;
export declare function loadExtensions(paths: readonly string[], options?: ExtensionLoaderOptions): Promise<LoadExtensionsResult>;
/** Explicit trusted factories or paths. Does not discover workspace extensions. */
export declare function createExtensionResourceLoader(options?: ExtensionLoaderOptions): Promise<ExtensionResourceLoader>;

/** Shortcut ids are host key strings. TUI key unions stay outside this facade. */
export type KeyId = string;
export type KeybindingsConfig = Record<string, KeyId | readonly KeyId[] | undefined>;
export interface ResourceDiagnostic { type: "warning" | "error" | "info"; message: string; path?: string }

export interface ExtensionShortcut {
  shortcut: KeyId; description?: string; extensionPath: string;
  handler: (ctx: ExtensionContext) => Awaitable<void>;
}
export interface CustomMessage<T = unknown> {
  role: "custom"; customType: string; content: string | (TextContent | ImageContent)[]; display: boolean; details?: T;
}
export interface CustomEntry<T = unknown> {
  type: "custom"; customType: string; data?: T; id?: string; parentId?: string | null; timestamp?: string;
}
export interface MessageRenderOptions { expanded: boolean; outputPad?: number }
export interface EntryRenderOptions { expanded: boolean }
export type MessageRenderer<T = unknown> = (
  message: CustomMessage<T>, options: MessageRenderOptions, theme?: unknown,
) => unknown;
export type EntryRenderer<T = unknown> = (
  entry: CustomEntry<T>, options: EntryRenderOptions, theme?: unknown,
) => unknown;

export interface ResolvedCommand extends RegisteredCommand { invocationName: string }

export interface ProjectTrustEvent { type: "project_trust"; cwd: string }
export type ProjectTrustEventDecision = "yes" | "no" | "undecided";
export interface ProjectTrustEventResult { trusted: ProjectTrustEventDecision; remember?: boolean }
export interface ProjectTrustUI {
  select(title: string, options: string[], opts?: { signal?: AbortSignal; timeout?: number }): Promise<string | undefined>;
  confirm(title: string, message: string, opts?: { signal?: AbortSignal; timeout?: number }): Promise<boolean>;
  input(title: string, placeholder?: string, opts?: { signal?: AbortSignal; timeout?: number }): Promise<string | undefined>;
  notify(message: string, type?: "info" | "warning" | "error"): void;
}
export interface ProjectTrustContext {
  cwd: string; mode: ExtensionMode; hasUI: boolean; ui: ProjectTrustUI;
}
export type ProjectTrustHandler = (
  event: ProjectTrustEvent, ctx: ProjectTrustContext,
) => Awaitable<ProjectTrustEventResult>;

export interface CompactOptions { customInstructions?: string }

export type RunnerExtensionAPI = ExtensionAPI;
export type RunnerExtensionFactory = ExtensionFactory;
export type ToolRenderers = {
  renderCall?: (...args: never[]) => unknown;
  renderResult?: (...args: never[]) => unknown;
  renderShell?: "self" | "default";
};
export type ToolRendererResolver = (name: string, next: () => ToolRenderers | undefined) => ToolRenderers | undefined;
export type MarkdownTransformer = (
  markdown: string, context: { messageType: string; isStreaming: boolean; availableWidth: number },
) => string;

export interface ExtensionActions {
  sendMessage: ExtensionAPI["sendMessage"]; sendUserMessage: ExtensionAPI["sendUserMessage"];
  appendEntry: ExtensionAPI["appendEntry"]; appendUsage: ExtensionAPI["appendUsage"];
  setSessionName: ExtensionAPI["setSessionName"]; getSessionName: ExtensionAPI["getSessionName"];
  setLabel: ExtensionAPI["setLabel"]; getActiveTools: ExtensionAPI["getActiveTools"];
  getAllTools: ExtensionAPI["getAllTools"]; getSettings: ExtensionAPI["getSettings"];
  setActiveTools: ExtensionAPI["setActiveTools"]; refreshTools: () => void;
  getCommands: ExtensionAPI["getCommands"]; setModel: ExtensionAPI["setModel"];
  getThinkingLevel: ExtensionAPI["getThinkingLevel"]; setThinkingLevel: ExtensionAPI["setThinkingLevel"];
}
export interface ExtensionContextActions {
  getModel: () => Model | undefined;
  getScopedModels: () => readonly { model: Model; thinkingLevel?: ThinkingLevel }[];
  isIdle: () => boolean; isProjectTrusted: () => boolean; getSignal: () => AbortSignal | undefined;
  abort: () => void; hasPendingMessages: () => boolean; shutdown: () => void;
  getContextUsage: () => ContextUsage | undefined; compact: (options?: CompactOptions) => void;
  getSystemPrompt: () => string; getSystemPromptOptions?: () => SystemPromptOptions;
  executeTool?: ExtensionToolContext["executeTool"];
  getCallableTools?: () => readonly ToolInfo[];
}
export interface ExtensionProviderActions {
  registerProvider?: (name: string, config: ProviderConfig) => void;
  registerNativeProvider?: (provider: NativeProvider) => void;
  unregisterProvider?: (name: string) => void;
  registerVirtualModel?: (definition: ExtensionVirtualModel) => void;
  unregisterVirtualModel?: (provider: string, id: string) => void;
}
export interface ExtensionCommandContextActions {
  waitForIdle: () => Promise<void>;
  newSession: NonNullable<ExtensionCommandContext["newSession"]>;
  fork: NonNullable<ExtensionCommandContext["fork"]>;
  navigateTree: ExtensionContext["navigateTree"];
  switchSession: NonNullable<ExtensionCommandContext["switchSession"]>;
  reload: () => Promise<void>;
}

/** Context created by the independent runner after bindCore(). */
export interface RunnerExtensionContext extends ExtensionContext {
  readonly ui: ExtensionUIContext; readonly mode: ExtensionMode; readonly hasUI: boolean;
  isProjectTrusted(): boolean; readonly signal: AbortSignal | undefined; shutdown(): void;
}
export interface RunnerExtensionCommandContext extends RunnerExtensionContext {
  newSession?: ExtensionCommandContext["newSession"];
  fork?: ExtensionCommandContext["fork"];
  switchSession?: ExtensionCommandContext["switchSession"];
}
export type ExtensionErrorListener = (error: ExtensionError) => void;
export type BeforeAgentStartTrigger =
  | Pick<BeforeAgentStartEvent, "messageType" | "prompt" | "images">
  | Pick<BeforeAgentStartEvent, "messageType" | "message">;
export interface BeforeAgentStartCombinedResult {
  messages: NonNullable<BeforeAgentStartEventResult["message"]>[];
  systemPromptOptions: SystemPromptOptions;
}
export interface BoundaryDispatchResult {
  entries: unknown[]; continue: boolean; context: BoundaryContext; valid: boolean;
}

type RunnerEmitEvent =
  | SessionStartEvent | McpServersChangeEvent | SessionInfoChangedEvent | SessionBeforeSwitchEvent | SessionBeforeForkEvent
  | SessionBeforeCompactEvent | SessionCompactEvent | SessionCompactFailedEvent | SessionShutdownEvent
  | SessionBeforeTreeEvent | SessionTreeEvent | AfterProviderResponseEvent | ProviderStreamEvent
  | AgentStartEvent | AgentEndEvent | AgentSettledEvent | TurnStartEvent
  | MessageStartEvent | MessageUpdateEvent | ToolExecutionStartEvent | ToolExecutionUpdateEvent
  | ToolExecutionEndEvent | ModelSelectEvent | ThinkingLevelSelectEvent;
type RunnerEmitResult<TEvent extends RunnerEmitEvent> =
  TEvent extends SessionBeforeSwitchEvent | SessionBeforeForkEvent ? SessionCancelResult | undefined
    : TEvent extends SessionBeforeCompactEvent ? SessionBeforeCompactResult | undefined
      : TEvent extends SessionBeforeTreeEvent ? SessionBeforeTreeResult | undefined
        : undefined;

/**
 * Independent runner. Same constructor as Pi: extensions, runtime, cwd, session manager, model registry.
 * bindCore installs session actions. dispose() releases this instance.
 */
export declare class ExtensionRunner {
  constructor(
    extensions: LoadedExtension[], runtime: ExtensionRuntime, cwd: string,
    sessionManager: ReadonlySessionManager, modelRegistry: ModelRegistry,
  );
  bindCore(actions: ExtensionActions, contextActions: ExtensionContextActions, providerActions?: ExtensionProviderActions): void;
  bindCommandContext(actions?: ExtensionCommandContextActions): void;
  setUIContext(uiContext?: ExtensionUIContext, mode?: ExtensionMode): void;
  getUIContext(): ExtensionUIContext; hasUI(): boolean;
  createContext(): RunnerExtensionContext;
  createCommandContext(): RunnerExtensionCommandContext;
  createToolContext(toolCallId: string, signal: AbortSignal | undefined): ExtensionToolContext;
  getExtensionPaths(): string[];
  getAllRegisteredTools(): RegisteredTool[];
  getToolDefinition(toolName: string): ToolDefinition | undefined;
  resolveToolRenderers(toolName: string, base?: () => ToolRenderers | undefined): ToolRenderers | undefined;
  getMarkdownTransformers(): MarkdownTransformer[];
  getFlags(): Map<string, ExtensionFlag>;
  setFlagValue(name: string, value: boolean | string): void;
  getFlagValues(): Map<string, boolean | string>;
  getShortcuts(resolvedKeybindings: KeybindingsConfig): Map<KeyId, ExtensionShortcut>;
  getShortcutDiagnostics(): ResourceDiagnostic[];
  getRegisteredCommands(): ResolvedCommand[];
  getCommand(name: string): ResolvedCommand | undefined;
  getCommandDiagnostics(): ResourceDiagnostic[];
  getMessageRenderer(customType: string): MessageRenderer | undefined;
  getEntryRenderer(customType: string): EntryRenderer | undefined;
  getModelRegistry(): ModelRegistry;
  getActiveTools(): string[];
  hasHandlers(eventType: string): boolean;
  onError(listener: ExtensionErrorListener): () => void;
  emitError(error: ExtensionError): void;
  emit<TEvent extends RunnerEmitEvent>(event: TEvent): Promise<RunnerEmitResult<TEvent>>;
  emitToolCall(event: ToolCallEvent): Promise<ToolCallEventResult | undefined>;
  emitToolResult(event: ToolResultEvent): Promise<ToolResultEventResult | undefined>;
  emitUserBash(event: UserBashEvent): Promise<UserBashEventResult | undefined>;
  emitContext(messages: AgentMessage[]): Promise<AgentMessage[]>;
  emitMessageEnd(event: MessageEndEvent): Promise<AgentMessage | undefined>;
  emitInput(
    text: string, images: ImageContent[] | undefined, source: InputSource, streamingBehavior?: "steer" | "followUp",
  ): Promise<InputEventResult>;
  emitBeforeAgentStart(
    trigger: BeforeAgentStartTrigger, systemPromptOptions: SystemPromptOptions,
  ): Promise<BeforeAgentStartCombinedResult>;
  emitBeforeProviderRequest(payload: unknown): Promise<unknown>;
  emitBeforeProviderHeaders(headers: Record<string, string | null>): Promise<Record<string, string | null>>;
  emitCacheWarmingDecision(event: CacheWarmingDecisionEvent): Promise<CacheWarmingAction>;
  emitBoundary(
    baseEvent: { type: "turn_end" | "agent_before_settle"; outcome: BoundaryState["outcome"] } & Partial<BoundaryState>,
    buildContext: (entries: unknown[]) => BoundaryContext | Promise<BoundaryContext>,
  ): Promise<BoundaryDispatchResult>;
  shutdown(): void;
  reportUnhandledMcpServers(): void;
  invalidate(message?: string): void;
  dispose(): void;
}

export declare function emitSessionShutdownEvent(
  runner: Pick<ExtensionRunner, "hasHandlers" | "emit">, event: SessionShutdownEvent,
): Promise<boolean>;
export declare function emitProjectTrustEvent(
  extensionsResult: LoadExtensionsResult, event: ProjectTrustEvent, ctx: ProjectTrustContext,
): Promise<{ result?: ProjectTrustEventResult; errors: ExtensionError[] }>;
