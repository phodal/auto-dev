import type { AgentTool } from "../../agent/js/index.mjs";
export * from "./core.mjs";
export { SessionManager } from "./session.mjs";
export { jsFormatSize as formatSize, jsTruncateHead as truncateHead } from "../../js-sdk/runtime/bindings.mjs";
export declare const DEFAULT_MAX_BYTES: number, DEFAULT_MAX_LINES: number;
export type ToolFactory = (cwd: string, options?: object) => AgentTool<any>;
export declare const createReadTool: ToolFactory, createWriteTool: ToolFactory, createEditTool: ToolFactory;
export declare const createBashTool: ToolFactory, createFindTool: ToolFactory, createGrepTool: ToolFactory, createLsTool: ToolFactory;
export {
  createReadTool as createReadToolDefinition, createWriteTool as createWriteToolDefinition, createEditTool as createEditToolDefinition,
  createBashTool as createBashToolDefinition, createFindTool as createFindToolDefinition,
  createGrepTool as createGrepToolDefinition, createLsTool as createLsToolDefinition,
};
export declare function withFileMutationQueue<T>(path: string, operation: () => Promise<T>): Promise<T>;
export declare function withFileMutationQueues<T>(paths: string[], operation: () => Promise<T>): Promise<T>;
export declare function getShellConfig(path?: string): { shell: string; args: string[] };
export interface BashOperations {
  exec(command: string, cwd: string, options: {
    onData: (data: Uint8Array) => void; signal?: AbortSignal; timeout?: number; env?: Record<string, string>;
  }): Promise<{ exitCode: number | null }>;
}
export declare function createLocalBashOperations(options: { trustedShell: true; shellPath?: string }): BashOperations;
export declare function relativizeFindResultPath(path: string, root: string): string;
