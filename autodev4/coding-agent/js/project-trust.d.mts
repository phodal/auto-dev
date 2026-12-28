/** Caller-injected lockfile. The Node adapter does not load a lock implementation. */
export interface ProjectTrustLockfile {
  lockSync(path: string, options?: { realpath?: boolean; lockfilePath?: string; fs?: ProjectTrustHost["fs"] }): () => void;
}

export type ProjectTrustDecision = boolean | null;

export interface ProjectTrustStoreEntry {
  path: string;
  decision: boolean;
}

export interface ProjectTrustUpdate {
  path: string;
  decision: ProjectTrustDecision;
}

export interface ProjectTrustOption {
  label: string;
  trusted: boolean;
  updates: ProjectTrustUpdate[];
  savedPath?: string;
}

/** Injected host ports. Production Node adapters fill fs and path. */
export interface ProjectTrustHost {
  fs: {
    existsSync(path: string): boolean;
    constants?: { O_NOFOLLOW?: number; O_NONBLOCK?: number; O_WRONLY?: number };
    mkdirSync(path: string, options?: { recursive?: boolean; mode?: number }): unknown;
    /** Real directory locks use these ports. In-memory locks can omit them. */
    readdirSync?(path: string): string[];
    rmdirSync?(path: string): void;
    utimesSync?(path: string, atime: Date, mtime: Date): void;
    openSync(path: string, flags: number | "wx", mode?: number): number;
    fstatSync(fd: number): { isFile(): boolean; dev: number; ino: number; size: number; birthtimeMs?: number };
    readFileSync(fd: number): Uint8Array;
    writeFileSync(fd: number, data: string, encoding: "utf-8"): void;
    fsyncSync?(fd: number): void;
    closeSync(fd: number): void;
    renameSync(from: string, to: string): void;
    unlinkSync(path: string): void;
    realpathSync(path: string): string;
    statSync(path: string): { isFile(): boolean; isDirectory(): boolean };
    lstatSync(path: string, options: { throwIfNoEntry: false }): {
      isFile(): boolean; isDirectory?(): boolean; dev: number; ino: number;
      size?: number; birthtimeMs?: number; mtimeMs?: number; mtime?: Date;
    } | undefined;
  };
  path: {
    isAbsolute(path: string): boolean;
    dirname(path: string): string;
    basename(path: string): string;
    join(...parts: string[]): string;
    resolve(...parts: string[]): string;
  };
  platform: string | (() => string);
  lockfile?: ProjectTrustLockfile;
  homeDir?: string;
  configDirName?: string;
}

export interface ProjectTrustStoreOptions {
  lockfile: ProjectTrustLockfile;
  host?: ProjectTrustHost;
  homeDir?: string;
  platform?: string;
  configDirName?: string;
}

export interface ProjectTrustProbeOptions {
  homeDir: string;
  host?: ProjectTrustHost;
  platform?: string;
  configDirName?: string;
}

export interface ProjectTrustPathOptions {
  host?: ProjectTrustHost;
  platform?: string;
  includeSessionOnly?: boolean;
  homeDir?: string;
  configDirName?: string;
}

/**
 * Locked JSON trust store for an explicit agent directory.
 * Construction requires lockfile.lockSync. Missing Kotlin fails in the adapter.
 * The adapter never reads a real home directory.
 */
export declare class ProjectTrustStore {
  constructor(agentDir: string, options: ProjectTrustStoreOptions);
  get(cwd: string): ProjectTrustDecision;
  getEntry(cwd: string): ProjectTrustStoreEntry | null;
  set(cwd: string, decision: ProjectTrustDecision): void;
  setMany(decisions: ProjectTrustUpdate[]): void;
}

/** Probe project-local resources. homeDir must be injected by the host. */
export declare function hasTrustRequiringProjectResources(
  cwd: string,
  options: ProjectTrustProbeOptions,
): boolean;

export declare function getProjectTrustOptions(
  cwd: string,
  options?: ProjectTrustPathOptions,
): ProjectTrustOption[];

export declare function getProjectTrustParentPath(
  cwd: string,
  options?: ProjectTrustPathOptions,
): string | undefined;
