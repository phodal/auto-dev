import type { AgentSessionResult, AgentTool, SessionOptions } from "./core.mjs";
import type { BashOperations, ToolFactory } from "./node.mjs";
import type { SessionServices } from "./runtime.mjs";
export { AgentSession } from "./core.mjs";
export { createAgentSessionServices } from "./runtime.mjs";
type LocalToolName = "read" | "write" | "edit" | "bash" | "powershell" | "find" | "grep" | "ls";
type LocalTools = Record<LocalToolName, AgentTool<any>>;
type ToolOptions = Partial<Record<LocalToolName, object>>;
export interface TrustedSessionOptions extends Omit<SessionOptions, "tools"> {
  tools?: SessionOptions["tools"] | readonly string[];
  noTools?: boolean;
  toolOptions?: ToolOptions;
  baseToolsOverride?: Partial<LocalTools>;
}
export declare function createAgentSession(options?: TrustedSessionOptions): Promise<AgentSessionResult>;
export declare function createAgentSessionFromServices(options: TrustedSessionOptions & { services: SessionServices }): Promise<AgentSessionResult>;
export declare function trustedLocalApi(presentation?: object, services?: object): {
  AgentSession: typeof import("./core.mjs").AgentSession;
  createAgentSession: typeof createAgentSession;
  createAgentSessionFromServices: typeof createAgentSessionFromServices;
};
export declare function createLocalBashOperations(options?: { trustedShell?: boolean; shellPath?: string }): BashOperations;
export declare const createBashTool: ToolFactory, createPowerShellTool: ToolFactory;
export { createBashTool as createBashToolDefinition, createPowerShellTool as createPowerShellToolDefinition };
export declare function createAllToolDefinitions(cwd: string, options?: ToolOptions): LocalTools;
export declare function createAllTools(cwd: string, options?: ToolOptions): LocalTools;
export declare function wrapToolDefinition<T extends AgentTool<any>>(definition: T, contextFactory?: (id: string, signal?: AbortSignal) => unknown): T;
