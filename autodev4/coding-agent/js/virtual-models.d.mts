import type {
  AgentMessage, AssistantMessage, Message, Model, ThinkingLevel,
} from "../../agent/js/index.mjs";

type Awaitable<T> = T | Promise<T>;

/** API id of virtual catalog entries. Requests for it fail unless routed first. */
export declare const VIRTUAL_MODEL_API: "pi-virtual";
/** Custom entry type that stores router state on the session branch. */
export declare const VIRTUAL_MODEL_STATE_ENTRY: "pi.virtual-model-state";

export type ModelRouteReason = "user" | "continuation" | "retry" | "direct";

export interface VirtualModelStateData<TState = unknown> {
  provider: string; modelId: string; state: TState;
}

export interface ModelRouteRequest<TState = unknown> {
  model: Model; thinkingLevel: ThinkingLevel; reason: ModelRouteReason;
  previous?: { model: Model; thinkingLevel?: ThinkingLevel };
  failed?: { model: Model; thinkingLevel?: ThinkingLevel; message: AssistantMessage };
  state?: TState; messages: readonly Message[]; signal?: AbortSignal;
}

export interface ModelRoute<TState = unknown> {
  model: Model; thinkingLevel: ThinkingLevel; state?: TState;
}

/** Runtime registration. `route` receives the request only; extension routers wrap this with a session context. */
export interface VirtualModelDefinition<TState = unknown> {
  provider: string; id: string; name: string;
  thinkingLevels?: readonly ThinkingLevel[];
  contextWindow?: number; maxTokens?: number; input?: ("text" | "image")[];
  route(request: ModelRouteRequest<TState>): Awaitable<ModelRoute<TState>>;
}

export interface BranchSelection { provider: string; modelId: string }

export interface VirtualBranchEntry {
  type?: string; provider?: string; modelId?: string; customType?: string;
  message?: { role?: string; api?: string; provider?: string; model?: string };
  data?: { provider?: string; modelId?: string; state?: unknown };
}

export declare function isVirtualModel(model: { api: string }): boolean;
export declare function findLatestResponse(messages: readonly AgentMessage[]): AssistantMessage | undefined;
export declare function getBranchSelection(
  branch: readonly VirtualBranchEntry[],
  getModel: (provider: string, modelId: string) => { api: string } | undefined | null,
): BranchSelection | undefined;
export declare function getVirtualModelState(
  branch: readonly VirtualBranchEntry[], provider: string, modelId: string,
): unknown;
export declare function createVirtualModel(definition: Omit<VirtualModelDefinition, "route">): Model;
