import type {
  EventBus, ExecCommand, ExtensionFactory, InlineExtension, LoadExtensionsResult,
} from "./extensions.mjs";

type Awaitable<T> = T | Promise<T>;

export type ResourceScope = "user" | "project" | "temporary";
export type ResourceOrigin = "package" | "top-level";

export interface ResourceSourceInfo {
  path: string;
  source: string;
  scope: ResourceScope;
  origin: ResourceOrigin;
  baseDir?: string;
  changelogPath?: string;
}

/** Package-manager metadata copied onto loaded extension sourceInfo. */
export interface ResourcePathMetadata {
  source: string;
  scope: ResourceScope;
  origin: ResourceOrigin;
  baseDir?: string;
  changelogPath?: string;
  packageRoot?: string;
}

export interface ProjectContextFile {
  path: string;
  content: string;
}

export interface ResourceCollision {
  resourceType: "extension" | "skill" | "prompt" | "theme";
  name: string;
  winnerPath: string;
  loserPath: string;
}

export interface ResourceDiagnostic {
  type: "warning" | "error" | "collision";
  message: string;
  path?: string;
  collision?: ResourceCollision;
}

export interface ResourceSkill {
  name: string;
  description: string;
  filePath: string;
  baseDir: string;
  sourceInfo: ResourceSourceInfo;
  disableModelInvocation: boolean;
}

export interface ResourcePrompt {
  name: string;
  description: string;
  argumentHint?: string;
  content: string;
  sourceInfo: ResourceSourceInfo;
  filePath: string;
}

export interface ResourceTheme {
  name?: string;
  sourcePath?: string;
  sourceInfo?: ResourceSourceInfo;
  colors: Record<string, string | number>;
  appearance?: string;
}

export interface ResourceSkills {
  skills: ResourceSkill[];
  diagnostics: ResourceDiagnostic[];
}

export interface ResourcePrompts {
  prompts: ResourcePrompt[];
  diagnostics: ResourceDiagnostic[];
}

export interface ResourceThemes {
  themes: ResourceTheme[];
  diagnostics: ResourceDiagnostic[];
}

export interface ResourceAgentsFiles {
  agentsFiles: ProjectContextFile[];
}

export interface TrustedResourceExtensionsResult extends LoadExtensionsResult {
  warnings: Array<{ path: string; warning: string }>;
}

/** Built-in factories supply `builtin:<name>` and must include a name. */
export type TrustedInlineExtension =
  | ExtensionFactory
  | {
    factory: ExtensionFactory;
    name?: string;
    path?: string;
    hidden?: boolean;
    replaceable?: boolean;
    builtin?: false;
  }
  | {
    factory: ExtensionFactory;
    name: string;
    builtin: true;
    hidden?: boolean;
    replaceable?: boolean;
    path?: string;
  };

export interface ResourceSettingsManager {
  reload(): Promise<void> | void;
  isProjectTrusted(): boolean;
  setProjectTrusted(value: boolean): void;
  getGlobalSettings(): Record<string, unknown>;
  getProjectSettings(): Record<string, unknown>;
}

export interface ResourceLoaderReloadOptions {
  resolveProjectTrust?: (input: { extensionsResult: LoadExtensionsResult }) => Awaitable<boolean>;
}

export interface ResourceExtensionPath {
  path: string;
  metadata: ResourcePathMetadata;
}

export interface ResourceExtensionPaths {
  skillPaths?: ResourceExtensionPath[];
  promptPaths?: ResourceExtensionPath[];
  themePaths?: ResourceExtensionPath[];
}

export interface ResourcePackageInstallRequest {
  source: string;
  scope: ResourceScope;
}

export interface ResourcePackageInstallFailure {
  source: string;
  scope: ResourceScope;
  message: string;
}

export interface ResolvedResource {
  path: string;
  enabled: boolean;
  metadata: ResourcePathMetadata;
}

export interface ResolvedResourcePaths {
  extensions: ResolvedResource[];
  skills: ResolvedResource[];
  prompts: ResolvedResource[];
  themes: ResolvedResource[];
  installFailures?: ResourcePackageInstallFailure[];
}

export interface ResourceExtensionSourceFlags {
  temporary?: boolean;
  local?: boolean;
}

export interface ResourcePackageProgressEvent {
  type: "start" | "progress" | "complete" | "error" | "result";
  action: "install" | "remove" | "update" | "clone" | "pull";
  source: string;
  message?: string;
}

export type ResourcePackageProgressCallback = (event: ResourcePackageProgressEvent) => void;

/**
 * Default local resolver only. The host must return an absolute installed directory.
 * Ignored when createPackageManager is supplied.
 */
export type ResourcePackageInstaller = (
  request: ResourcePackageInstallRequest,
) => Awaitable<string>;

/** Resolver used by the loader: resolve, CLI sources, optional progress. */
export interface ResourcePackageManager {
  resolve(): Awaitable<ResolvedResourcePaths>;
  resolveExtensionSources(
    sources: readonly string[],
    flags?: ResourceExtensionSourceFlags,
  ): Awaitable<ResolvedResourcePaths>;
  setProgressCallback?(callback: ResourcePackageProgressCallback | undefined): void;
}

/** Loader options after cwd/agentDir resolution, plus discovered builtin names. */
export interface ResourcePackageManagerRequest extends TrustedResourceLoaderOptions {
  cwd: string;
  agentDir: string;
  settingsManager: ResourceSettingsManager;
  builtinExtensions: readonly string[];
}

export interface TrustedResourceLoaderCapabilities {
  /** Grants pi.exec only to extensions loaded by this host. */
  execCommand?: ExecCommand;
  installPackage?: ResourcePackageInstaller;
  createPackageManager?: (request: ResourcePackageManagerRequest) => ResourcePackageManager;
}

/** Explicit trusted Node resource loading. cwd and agentDir are required. */
export interface TrustedResourceLoaderOptions {
  /** Grants pi.exec only to extensions loaded by this host. */
  execCommand?: ExecCommand;
  cwd: string;
  agentDir: string;
  settingsManager?: ResourceSettingsManager;
  /** Project package, skill, prompt, theme and SYSTEM access. Default is untrusted. */
  projectTrusted?: boolean;
  /**
   * When the project is not trusted, AGENTS context files stay unread unless this is true.
   * SYSTEM and cwd/.pi resources still require projectTrusted.
   */
  readProjectContext?: boolean;
  eventBus?: EventBus;
  additionalExtensionPaths?: string[];
  additionalSkillPaths?: string[];
  additionalPromptTemplatePaths?: string[];
  additionalThemePaths?: string[];
  extensionFactories?: TrustedInlineExtension[];
  noExtensions?: boolean;
  disabledBuiltinExtensions?: string[];
  noSkills?: boolean;
  noPromptTemplates?: boolean;
  noThemes?: boolean;
  noContextFiles?: boolean;
  systemPrompt?: string;
  appendSystemPrompt?: string[];
  sdkImport?: boolean;
  typeboxUrl?: string;
  importer?: (source: string) => Promise<{ default: unknown }>;
  extensionsOverride?: (base: LoadExtensionsResult) => LoadExtensionsResult;
  skillsOverride?: (base: ResourceSkills) => ResourceSkills;
  promptsOverride?: (base: ResourcePrompts) => ResourcePrompts;
  themesOverride?: (base: ResourceThemes) => ResourceThemes;
  agentsFilesOverride?: (base: ResourceAgentsFiles) => ResourceAgentsFiles;
  systemPromptOverride?: (base: string | undefined) => string | undefined;
  appendSystemPromptOverride?: (base: string[]) => string[];
  onPackageProgress?: ResourcePackageProgressCallback;
}

export declare function loadProjectContextFiles(options: {
  cwd: string;
  agentDir: string;
}): ProjectContextFile[];

export declare class DefaultResourceLoader {
  constructor(options: TrustedResourceLoaderOptions, capabilities?: TrustedResourceLoaderCapabilities);
  getExtensions(): TrustedResourceExtensionsResult;
  getSkills(): ResourceSkills;
  getPrompts(): ResourcePrompts;
  getThemes(): ResourceThemes;
  getAgentsFiles(): ResourceAgentsFiles;
  getSystemPrompt(): string | undefined;
  getSystemPromptSource(): { path: string } | undefined;
  getAppendSystemPrompt(): string[];
  getAppendSystemPromptSources(): Array<{ path: string }>;
  extendResources(paths: ResourceExtensionPaths): void;
  loadProjectTrustExtensions(): Promise<LoadExtensionsResult>;
  reload(options?: ResourceLoaderReloadOptions): Promise<void>;
  dispose(): Promise<void>;
}
