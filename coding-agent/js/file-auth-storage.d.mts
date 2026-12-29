import type { AuthStorage, AuthStorageBackend, AuthStorageLockResult } from "./auth-storage.mjs";
import type { ConfigValues } from "./config-values.mjs";
import type { RuntimeAuthOptions } from "./model-runtime.mjs";

/** The backend validates that the supplied JSON file path is absolute at runtime. */
export type AbsoluteAuthJsonPath = string;

/** Caller-injected lockfile. The Node backend does not load a lock implementation on its own. */
export interface FileAuthLockfile {
  lockSync(path: string): () => void;
  lock(
    path: string,
    options?: {
      retries?: number;
      stale?: number;
      onCompromised?(error: Error): void;
    },
  ): Promise<() => Promise<void>>;
}

export interface OpenFileAuthStorageOptions {
  lockfile: FileAuthLockfile;
  configValues?: ConfigValues;
}

/**
 * File backend for an explicit absolute JSON file path.
 * Construction requires lockfile. Missing Kotlin fails in the adapter.
 */
export declare class FileAuthStorageBackend implements AuthStorageBackend {
  constructor(authPath: AbsoluteAuthJsonPath, lockfile: FileAuthLockfile);
  withLock<T>(fn: (current: string | undefined) => AuthStorageLockResult<T>): T;
  withLockAsync<T>(
    fn: (current: string | undefined) => Promise<AuthStorageLockResult<T>>,
    options?: RuntimeAuthOptions,
  ): Promise<T>;
}

/** Opens file-backed storage for authPath. lockfile is required; configValues stays optional. */
export declare function openFileAuthStorage(
  authPath: AbsoluteAuthJsonPath,
  options: OpenFileAuthStorageOptions,
): AuthStorage;
