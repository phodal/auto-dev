import type {
  RuntimeAuthOptions, RuntimeCredential, RuntimeCredentialInfo, RuntimeCredentialStore,
} from "./model-runtime.mjs";

/** Async credential store overlay for non-persistent runtime API keys. */
export declare class RuntimeCredentials implements RuntimeCredentialStore {
  constructor(store: RuntimeCredentialStore);
  setRuntimeApiKey(providerId: string, apiKey: string): void;
  removeRuntimeApiKey(providerId: string): void;
  hasRuntimeApiKey(providerId: string): boolean;
  read(providerId: string, options?: RuntimeAuthOptions): Promise<RuntimeCredential | undefined>;
  list(options?: RuntimeAuthOptions): Promise<readonly RuntimeCredentialInfo[]>;
  modify(
    providerId: string,
    fn: (current: RuntimeCredential | undefined) => Promise<RuntimeCredential | undefined> | RuntimeCredential | undefined,
    options?: RuntimeAuthOptions,
  ): Promise<RuntimeCredential | undefined>;
  /** Resolves when every modification started so far is written or failed. */
  settled(): Promise<void>;
  delete(providerId: string, options?: RuntimeAuthOptions): Promise<void>;
}
