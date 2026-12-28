import type { EventBus, ExecCommand, ExtensionRuntime, LoadExtensionsResult } from "./extensions.mjs";

/** Options for explicit trusted Node directory loading. Empty objects are valid. */
export interface TrustedExtensionLoadOptions {
  /** Grants pi.exec only to extensions loaded by this host. */
  execCommand?: ExecCommand;
  eventBus?: EventBus;
  runtime?: ExtensionRuntime;
  importer?: (source: string) => Promise<{ default: unknown }>;
  /** Map `@earendil-works/pi-coding-agent` to this package. Default is off. */
  sdkImport?: boolean;
  /** Host-supplied file URL for a missing TypeBox dependency when sdkImport is enabled. */
  typeboxUrl?: string;
  /** Supply this to bind getAgentDir when loading explicit paths. */
  agentDir?: string;
}

export interface TrustedLoadExtensionsResult extends LoadExtensionsResult {
  warnings: Array<{ path: string; warning: string }>;
  dispose(): Promise<void>;
  reload(): Promise<void>;
}

/** Discover cwd and agentDir extension directories, then load configured paths. */
export declare function discoverAndLoadExtensions(
  paths: readonly string[],
  cwd: string,
  agentDir: string,
  options?: TrustedExtensionLoadOptions,
): Promise<TrustedLoadExtensionsResult>;

/** Load the given extension paths. cwd is required; this is not the SDK options-object loader. */
export declare function loadExtensions(
  paths: readonly string[],
  cwd: string,
  options?: TrustedExtensionLoadOptions,
): Promise<TrustedLoadExtensionsResult>;

/** Cache factories within one workspace and import policy. Runtime state is never cached. */
export declare const loadExtensionsCached: typeof loadExtensions;
export declare function clearExtensionCache(): void;
