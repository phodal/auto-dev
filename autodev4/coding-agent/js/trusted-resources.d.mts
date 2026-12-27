import type {
  InlineExtension, LoadExtensionsResult, ResourceAgentsFiles, ResourcePrompts, ResourceSkills, SourceInfo,
} from "./extensions.mjs";

export interface ProjectContextFile {
  path: string;
  content: string;
}

export interface ResourceDiagnostic {
  type: "warning" | "error" | "collision" | "info";
  message: string;
  path?: string;
  collision?: { resourceType: string; name: string; winnerPath: string; loserPath: string };
}

export interface ResourceTheme {
  name?: string;
  sourcePath?: string;
  sourceInfo?: SourceInfo;
  colors: Record<string, string | number>;
  appearance?: string;
}

export interface ResourceThemes {
  themes: ResourceTheme[];
  diagnostics: ResourceDiagnostic[];
}

export interface ResourceSettingsManager {
  reload(): Promise<void> | void;
  isProjectTrusted(): boolean;
  setProjectTrusted(value: boolean): void;
  getGlobalSettings(): Record<string, unknown>;
  getProjectSettings(): Record<string, unknown>;
}

export interface ResourceLoaderReloadOptions {
  resolveProjectTrust?: (input: { extensionsResult: LoadExtensionsResult }) => Promise<boolean> | boolean;
}

export interface ResourceExtensionPath {
  path: string;
  metadata: {
    source: string;
    scope: "user" | "project" | "temporary";
    origin: "package" | "top-level";
    baseDir?: string;
    changelogPath?: string;
  };
}

export interface ResourceExtensionPaths {
  skillPaths?: ResourceExtensionPath[];
  promptPaths?: ResourceExtensionPath[];
  themePaths?: ResourceExtensionPath[];
}

/** Explicit trusted Node resource loading. cwd and agentDir are required. */
export interface TrustedResourceLoaderOptions {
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
  eventBus?: { on(channel: string, handler: (data: unknown) => void): () => void; emit(channel: string, data: unknown): void };
  additionalExtensionPaths?: string[];
  additionalSkillPaths?: string[];
  additionalPromptTemplatePaths?: string[];
  additionalThemePaths?: string[];
  extensionFactories?: InlineExtension[];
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
  onPackageProgress?: (event: unknown) => void;
}

export declare function loadProjectContextFiles(options: {
  cwd: string;
  agentDir: string;
}): ProjectContextFile[];

export declare class DefaultResourceLoader {
  constructor(options: TrustedResourceLoaderOptions);
  getExtensions(): LoadExtensionsResult;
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
