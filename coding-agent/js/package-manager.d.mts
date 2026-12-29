type Awaitable<T> = T | Promise<T>;

export type SourceScope = "user" | "project" | "temporary";
export type MissingSourceAction = "install" | "skip" | "error";
export type PackageCommandOutput = "inherit" | "capture";

export interface PathMetadata {
  source: string;
  scope: SourceScope;
  origin: "package" | "top-level";
  baseDir?: string;
  changelogPath?: string;
  packageRoot?: string;
}

export interface ResolvedResource {
  path: string;
  enabled: boolean;
  metadata: PathMetadata;
}

export interface PackageInstallFailure {
  source: string;
  scope: SourceScope;
  message: string;
}

export interface ResolvedPaths {
  extensions: ResolvedResource[];
  skills: ResolvedResource[];
  prompts: ResolvedResource[];
  themes: ResolvedResource[];
  installFailures?: PackageInstallFailure[];
}

export interface ProgressEvent {
  type: "start" | "progress" | "complete" | "error" | "result";
  action: "install" | "remove" | "update" | "clone" | "pull";
  source: string;
  message?: string;
}

export type ProgressCallback = (event: ProgressEvent) => void;

export interface ConfiguredPackage {
  source: string;
  scope: "user" | "project";
  filtered: boolean;
  installedPath?: string;
}

export interface GitSource {
  type: "git";
  repo: string;
  host: string;
  path: string;
  ref?: string;
  pinned: boolean;
}

export interface NpmSource {
  type: "npm";
  spec: string;
  name: string;
  version?: string;
  range?: string;
  pinned: boolean;
}

export interface LocalSource {
  type: "local";
  path: string;
}

export type ParsedSource = NpmSource | GitSource | LocalSource;

export interface PackageManagerSettings {
  isProjectTrusted?(): boolean;
  isTrusted?(): boolean;
  getGlobalSettings?(): Record<string, unknown> | string;
  getProjectSettings?(): Record<string, unknown> | string;
  snapshot?(layer: string): string;
  /** Apply the edit to the latest list under the storage lock. Throw or return false on failure. */
  editPackages?(scope: "global" | "project", edit: (current: unknown[]) => unknown[]): void | boolean;
  setPackages?(packages: unknown[]): void;
  setProjectPackages?(packages: unknown[]): void;
  setValue?(path: string | string[], value: unknown, scope?: string): void;
  set?(layer: string, path: string[], raw: string | null): void;
  patch?(layer: string, raw: string): void;
}

export interface PackageManagerOptions {
  cwd: string;
  agentDir: string;
  settingsManager: PackageManagerSettings;
  builtinExtensions?: string[];
  homeDir?: string;
  commandOutput?: PackageCommandOutput;
  host?: Partial<PackageManagerHost>;
  platform?: string;
}

export interface PackageManagerHost {
  fs: {
    existsSync(path: string): boolean;
    mkdirSync?(path: string, options?: { recursive?: boolean; mode?: number }): unknown;
    readdirSync?(path: string): string[];
    readFileSync?(path: string, encoding: string): string;
    realpathSync?(path: string): string;
    statSync?(path: string): { isFile(): boolean; isDirectory(): boolean };
    lstatSync?(path: string): { isSymbolicLink(): boolean };
  };
  path: {
    sep?: string;
    isAbsolute?(path: string): boolean;
    dirname(path: string): string;
    basename(path: string): string;
    join(...parts: string[]): string;
    resolve(...parts: string[]): string;
    relative(from: string, to: string): string;
  };
  platform?: string;
  fileURLToPath?(value: string): string;
  resolvePath?(value: string, base?: string, options?: { trim?: boolean; expandTilde?: boolean }): string;
  hashSha256?(value: string): string;
  /** Return verified, inflated Git object bytes as Latin-1. Omit to disable loose tag reads on a custom fs. */
  readLooseGitObject?(path: string, id: string): string | undefined;
  /** Explicit install hook. The adapter never supplies this by default. */
  installPackage?(request: { source: string; scope: SourceScope }): Awaitable<string>;
  removePackage?(request: { source: string; scope: "user" | "project" }): Awaitable<void>;
  /** Return a new absolute directory if the updated package changes location. */
  updatePackage?(request: { source: string; scope: "user" | "project" }): Awaitable<string | void>;
}

export interface PackageManager {
  resolve(onMissing?: (source: string) => Promise<MissingSourceAction>): Promise<ResolvedPaths>;
  install(source: string, options?: { local?: boolean }): Promise<void>;
  installAndPersist(source: string, options?: { local?: boolean }): Promise<void>;
  remove(source: string, options?: { local?: boolean }): Promise<void>;
  removeAndPersist(source: string, options?: { local?: boolean }): Promise<boolean>;
  update(source?: string): Promise<void>;
  listConfiguredPackages(): ConfiguredPackage[];
  resolveExtensionSources(
    sources: string[],
    options?: { local?: boolean; temporary?: boolean },
  ): Promise<ResolvedPaths>;
  addSourceToSettings(source: string, options?: { local?: boolean }): boolean;
  removeSourceFromSettings(source: string, options?: { local?: boolean }): boolean;
  setProgressCallback(callback: ProgressCallback | undefined): void;
  getInstalledPath(source: string, scope: "user" | "project"): string | undefined;
}

/** Parse a git package URL. Returns null when the source is not a supported git URL. */
export declare function parseGitUrl(source: string): GitSource | null;

/**
 * Local and settings-backed package manager. Missing remotes stay uninstalled
 * unless the host supplies installPackage and resolve receives an explicit install decision.
 */
export declare class DefaultPackageManager implements PackageManager {
  constructor(options: PackageManagerOptions, host?: Partial<PackageManagerHost>);
  resolve(onMissing?: (source: string) => Promise<MissingSourceAction>): Promise<ResolvedPaths>;
  install(source: string, options?: { local?: boolean }): Promise<void>;
  installAndPersist(source: string, options?: { local?: boolean }): Promise<void>;
  remove(source: string, options?: { local?: boolean }): Promise<void>;
  removeAndPersist(source: string, options?: { local?: boolean }): Promise<boolean>;
  update(source?: string): Promise<void>;
  listConfiguredPackages(): ConfiguredPackage[];
  resolveExtensionSources(
    sources: string[],
    options?: { local?: boolean; temporary?: boolean },
  ): Promise<ResolvedPaths>;
  addSourceToSettings(source: string, options?: { local?: boolean }): boolean;
  removeSourceFromSettings(source: string, options?: { local?: boolean }): boolean;
  setProgressCallback(callback: ProgressCallback | undefined): void;
  getInstalledPath(source: string, scope: "user" | "project"): string | undefined;
  parseSource(source: string): ParsedSource;
  getPackageIdentity(source: string, scope?: SourceScope): string;
  getNpmInstallPath(source: NpmSource, scope: SourceScope): string;
  getGitInstallPath(source: GitSource, scope: SourceScope): string;
}
