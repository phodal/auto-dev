import type {
  Agent, AgentEvent, AgentMessage, AgentOptions, AgentTool, AssistantMessageSource,
  ImageContent, Model, SimpleStreamOptions, ThinkingLevel, TranscriptContext,
} from "../../agent/js/index.mjs";
import type { JsAgentSession } from "../../js-sdk/runtime/bindings.mjs";
import type { ExtensionResourceLoader, LoadExtensionsResult, SystemPromptOptions, ToolDefinition } from "./extensions.mjs";
import type { ModelRuntime } from "./model-runtime.mjs";
import type { SessionManager } from "./session-core.mjs";

export { Agent } from "../../agent/js/index.mjs";
export type * from "../../agent/js/index.mjs";
export { SessionManager } from "./session-core.mjs";
export * from "./image-normalization.mjs";
export type { ToolDefinition, ExtensionResourceLoader, LoadExtensionsResult } from "./extensions.mjs";

export interface SessionOptions extends Pick<AgentOptions, "getApiKey" | "streamFn" | "beforeToolCall" | "afterToolCall"> {
  cwd?: string;
  agentDir?: string;
  agent?: Agent;
  model?: Model;
  modelRuntime?: ModelRuntime;
  sessionManager?: SessionManager;
  settingsManager?: object;
  resourceLoader?: Partial<ExtensionResourceLoader>;
  tools?: readonly (AgentTool<any> | ToolDefinition<any>)[];
  hostTools?: SessionOptions["tools"];
  thinkingLevel?: ThinkingLevel;
  modelFallbackMessage?: string;
  configureProvider?: boolean;
  customStream?: boolean;
}
export type CreateAgentSessionOptions = SessionOptions & (
  { agent: Agent } | { model: Model } | { modelRuntime: ModelRuntime } | { resourceLoader: Partial<ExtensionResourceLoader> }
);
export interface PromptOptions {
  images?: ImageContent[];
  streamingBehavior?: "steer" | "followUp";
  expandPromptTemplates?: boolean;
  source?: "interactive" | "rpc" | "extension";
}
export type SessionEvent = AgentEvent | { type: string; [key: string]: unknown };
export interface AgentSession extends Omit<JsAgentSession, "agent" | "sessionManager" | "model" | "messages" | "thinkingLevel" | "extensionsResult" | "subscribe" | "prompt" | "abort"> {
  readonly agent: Agent;
  readonly sessionManager: SessionManager;
  readonly model: Model | undefined;
  readonly messages: AgentMessage[];
  readonly thinkingLevel: ThinkingLevel;
  readonly extensionsResult: LoadExtensionsResult | undefined;
  subscribe(listener: (event: SessionEvent) => void | Promise<void>): () => void;
  prompt(text: string, options?: PromptOptions): Promise<void>;
  abort(): Promise<void>;
}
export declare class AgentSession {
  constructor(options: SessionOptions & { agent: Agent; sessionManager: SessionManager; cwd: string });
}
export interface AgentSessionResult {
  session: AgentSession;
  extensionsResult: LoadExtensionsResult | undefined;
  modelFallbackMessage?: string;
}
export declare function createAgentSession(options: CreateAgentSessionOptions): Promise<AgentSessionResult>;

export declare function streamModel(model: Model, context: TranscriptContext, options?: SimpleStreamOptions): AssistantMessageSource;
export declare const streamOpenAICompletions: typeof streamModel;
export declare const streamOpenAIResponses: typeof streamModel;
export declare const streamAnthropic: typeof streamModel;
export declare const streamSimpleMistral: typeof streamModel;
export declare const streamPiMessages: typeof streamModel;
export declare const streamOpenAICodexResponses: typeof streamModel;
export declare const COMPACTION_SUMMARY_PREFIX: string, COMPACTION_SUMMARY_SUFFIX: string;
export declare const BRANCH_SUMMARY_PREFIX: string, BRANCH_SUMMARY_SUFFIX: string;
export declare const defaultModelPerProvider: Readonly<Record<string, string>>;
export declare function normalizeBuildSystemPromptOptions(input: Partial<SystemPromptOptions> & { cwd: string }): SystemPromptOptions;
export declare function withPiPrompt(paths: { readmePath: string; docsPath: string; examplesPath: string }): {
  buildSystemPrompt: typeof import("./core.mjs").buildSystemPrompt;
  buildSystemPromptState: typeof import("./core.mjs").buildSystemPromptState;
  buildSystemPromptSections: typeof import("./core.mjs").buildSystemPromptSections;
  diffSystemPromptSections: typeof import("./core.mjs").diffSystemPromptSections;
  normalizeBuildSystemPromptOptions: typeof normalizeBuildSystemPromptOptions;
  presentation: object;
};
export {
  jsResolveTreeNavigationTarget as resolveTreeNavigationTarget,
  jsBashExecutionToText as bashExecutionToText, jsBashTruncationNote as bashTruncationNote,
  jsCreateBranchSummaryMessage as createBranchSummaryMessage, jsCreateCompactionSummaryMessage as createCompactionSummaryMessage,
  jsCreateCustomMessage as createCustomMessage, jsConvertToLlm as convertToLlm,
  jsBuildSystemPrompt as buildSystemPrompt, jsBuildSystemPromptState as buildSystemPromptState,
  jsBuildSystemPromptSections as buildSystemPromptSections, jsDiffSystemPromptSections as diffSystemPromptSections,
  jsCreateUsageTotals as createUsageTotals, jsAddUsageToTotals as addUsageToTotals, jsCombineUsage as combineUsage,
  jsEstimateMessagesTokens as estimateMessagesTokens, jsGetUsageCostBreakdown as getUsageCostBreakdown,
  jsGetSessionStats as getSessionStats, jsGetContextUsage as getContextUsage, jsToJsonEvent as toJsonEvent,
  jsResolveModelReference as resolveModelReference, jsFindExactModelReferenceMatch as findExactModelReferenceMatch,
  jsResolveModelScopeFromModels as resolveModelScopeFromModels, jsResolveModelScopeWithDiagnostics as resolveModelScopeWithDiagnostics,
  jsResolveCliModel as resolveCliModel, jsFindProviderDefault as findProviderDefault, jsFindInitialModel as findInitialModel,
} from "../../js-sdk/runtime/bindings.mjs";
