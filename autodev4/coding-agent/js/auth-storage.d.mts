import type { ConfigValues } from "./config-values.mjs";
import type {
  RuntimeAuthOptions, RuntimeCredential, RuntimeCredentialInfo, RuntimeCredentialStore,
} from "./model-runtime.mjs";

export type AuthStorageData = Record<string, RuntimeCredential>;

export interface AuthStorageLockResult<T> {
  result: T;
  next?: string;
}

/** Injected backend. withLock callbacks receive the current text, or undefined when empty. */
export interface AuthStorageBackend {
  withLock<T>(fn: (current: string | undefined) => AuthStorageLockResult<T>): T;
  withLockAsync<T>(
    fn: (current: string | undefined) => Promise<AuthStorageLockResult<T>>,
    options?: RuntimeAuthOptions,
  ): Promise<T>;
}

/**
 * Credential store over an injected backend. Missing Kotlin fails in the adapter.
 * This class never opens files, never reads process environment, and has no default disk path.
 */
export declare class AuthStorage implements RuntimeCredentialStore {
  private constructor();
  static inMemory(data?: AuthStorageData, configValues?: ConfigValues): AuthStorage;
  static fromStorage(backend: AuthStorageBackend, configValues?: ConfigValues): AuthStorage;
  reload(): void;
  read(providerId: string, options?: RuntimeAuthOptions): Promise<RuntimeCredential | undefined>;
  list(options?: RuntimeAuthOptions): Promise<readonly RuntimeCredentialInfo[]>;
  modify(
    providerId: string,
    fn: (current: RuntimeCredential | undefined) => Promise<RuntimeCredential | undefined> | RuntimeCredential | undefined,
    options?: RuntimeAuthOptions,
  ): Promise<RuntimeCredential | undefined>;
  delete(providerId: string, options?: RuntimeAuthOptions): Promise<void>;
}
