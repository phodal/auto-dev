import type { ModelsStore, ModelsStoreEntry } from "./extensions.mjs";
import type { AuthStorageBackend } from "./auth-storage.mjs";
import type { FileAuthLockfile } from "./file-auth-storage.mjs";
import type { AbsoluteModelsJsonPath } from "./model-config.mjs";

/** POSIX or Windows absolute path to a local models-store JSON file. */
export type AbsoluteModelsStoreJsonPath = AbsoluteModelsJsonPath;

export interface ModelsStoreOperationOptions {
  signal?: AbortSignal;
}

/** Caller-injected host ports. Production Node adapters fill fs and path. */
export interface FileModelsStoreHost {
  fs: {
    existsSync(path: string): boolean;
    mkdirSync(path: string, options?: { recursive?: boolean; mode?: number }): unknown;
    readFileSync(path: string, encoding: string): string;
    writeFileSync(
      path: string,
      data: string,
      options?: { encoding?: string; mode?: number; flag?: string },
    ): void;
    lstatSync(
      path: string,
      options?: { throwIfNoEntry?: boolean },
    ): { isFile(): boolean; isDirectory(): boolean } | undefined;
    realpathSync(path: string): string;
    statSync(
      path: string,
      options?: { bigint?: boolean },
    ): {
      dev: bigint | number;
      ino: bigint | number;
      size: bigint | number;
      mtimeNs?: bigint;
      ctimeNs?: bigint;
      isFile(): boolean;
      isDirectory(): boolean;
    };
  };
  path: {
    isAbsolute(path: string): boolean;
    dirname(path: string): string;
    basename(path: string): string;
    join(...parts: string[]): string;
  };
  lockfile: FileAuthLockfile;
  platform(): string;
}

export interface FileModelsStoreLockfileOptions {
  lockfile: FileAuthLockfile;
  storage?: AuthStorageBackend;
  host?: FileModelsStoreHost;
}

export interface FileModelsStoreStorageOptions {
  storage: AuthStorageBackend;
  lockfile?: FileAuthLockfile;
  host?: FileModelsStoreHost;
}

export type FileModelsStoreOptions = FileModelsStoreLockfileOptions | FileModelsStoreStorageOptions;

/**
 * Locked JSON models store for an explicit absolute path.
 * Construction requires lockfile or an injected storage backend.
 * Missing Kotlin fails in the adapter. No default agent directory is read.
 */
export declare class FileModelsStore implements ModelsStore {
  constructor(modelsPath: AbsoluteModelsStoreJsonPath, options: FileModelsStoreOptions);
  static fromStorage(
    storage: AuthStorageBackend,
    modelsPath: AbsoluteModelsStoreJsonPath,
    options?: Omit<FileModelsStoreStorageOptions, "storage">,
  ): FileModelsStore;
  read(providerId: string, options?: ModelsStoreOperationOptions): Promise<ModelsStoreEntry | undefined>;
  write(providerId: string, entry: ModelsStoreEntry, options?: ModelsStoreOperationOptions): Promise<void>;
  delete(providerId: string, options?: ModelsStoreOperationOptions): Promise<void>;
}

/** Opens a file-backed models store. lockfile or storage is required. */
export declare function openFileModelsStore(
  modelsPath: AbsoluteModelsStoreJsonPath,
  options: FileModelsStoreOptions,
): FileModelsStore;
