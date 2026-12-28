import type {
  AssistantMessage, AssistantMessageSource, Message, Model, SimpleStreamOptions, TranscriptContext,
} from "../../agent/js/index.mjs";
import type {
  AssistantImages, ClassifierContext, ClassifierModel, ClassifierResult, ClassifyFn, DeferredHandle,
  GenerateImagesFn, ImageModel, ImagesContext, ModelsStore, ModelType, NativeProvider, ProviderClassifyOptions,
  ProviderConfig, ProviderImagesOptions, ProviderModelConfig, RefreshModelsContext,
} from "./extensions.mjs";
import type { ModelRoute, ModelRouteReason, VirtualModelDefinition } from "./virtual-models.mjs";
import type { AbsoluteModelsJsonPath } from "./model-config.mjs";
import type { ConfigValues } from "./config-values.mjs";

export type { NativeProvider, ProviderConfig, ProviderModelConfig };
export type { ModelRoute, ModelRouteReason, VirtualModelDefinition };
export type { DeferredHandle };
export type { AbsoluteModelsJsonPath };
export type { ModelsStore, RefreshModelsContext };

export type CredentialSynchronizationOperation = "login" | "logout" | "setRuntimeApiKey" | "removeRuntimeApiKey";

export declare class CredentialSynchronizationError extends Error {
  readonly providerId: string;
  readonly operation: CredentialSynchronizationOperation;
  readonly credential: RuntimeCredential | undefined;
  constructor(
    providerId: string,
    operation: CredentialSynchronizationOperation,
    credential: RuntimeCredential | undefined,
    options?: ErrorOptions,
  );
}

export interface RuntimeApiKeyCredential {
  type: "api_key";
  key?: string;
  env?: Record<string, string>;
}
export interface RuntimeOAuthCredential {
  type: "oauth";
  access: string;
  refresh: string;
  expires: number;
}
export type RuntimeCredential = RuntimeApiKeyCredential | RuntimeOAuthCredential;

export interface RuntimeCredentialInfo { providerId: string; type: "api_key" | "oauth" }

export interface RuntimeCredentialStore {
  read(providerId: string, options?: RuntimeAuthOptions): Promise<RuntimeCredential | undefined>;
  list(options?: RuntimeAuthOptions): Promise<readonly RuntimeCredentialInfo[]>;
  modify(
    providerId: string,
    update: (current: RuntimeCredential | undefined) => Promise<RuntimeCredential | undefined> | RuntimeCredential | undefined,
    options?: RuntimeAuthOptions,
  ): Promise<RuntimeCredential | undefined>;
  delete(providerId: string, options?: RuntimeAuthOptions): Promise<void>;
}

/** Host lookup for image and classifier APIs. Production does not register a global registry. */
export interface RuntimeApiProviders {
  getImagesApiProvider?(api: string): { generateImages: GenerateImagesFn } | undefined;
  getClassifierApiProvider?(api: string): { classify: ClassifyFn } | undefined;
}

/**
 * Local runtime. modelsPath is an absolute JSON file in a caller-chosen directory; null or
 * omission skips disk catalogs and does not fall back to a home agent directory. Network
 * discovery, disk credential files and disk catalog stores stay disabled. Login requires
 * an explicitly injected credentials store. modelsStore and apiProviders are used only when
 * the caller injects them.
 */
type ModelsStoreOpener = (path: AbsoluteModelsJsonPath) => ModelsStore;
type StoreOptions =
  | { modelsStore: ModelsStore; modelsStorePath?: AbsoluteModelsJsonPath | null; openModelsStore?: ModelsStoreOpener }
  | { modelsStore?: undefined; modelsStorePath?: null; openModelsStore?: ModelsStoreOpener }
  | { modelsStore?: undefined; modelsStorePath: AbsoluteModelsJsonPath | null; openModelsStore: ModelsStoreOpener };

export type CreateModelRuntimeOptions = StoreOptions & {
  modelsPath?: AbsoluteModelsJsonPath | null;
  /** Optional host capability. No ambient environment or shell is enabled by default. */
  configValues?: ConfigValues;
  allowModelNetwork?: false;
  credentials?: RuntimeCredentialStore;
  /** Host-owned providers retained underneath replaceable extension registrations. */
  builtinProviders?: readonly NativeRuntimeProvider[];
  apiProviders?: RuntimeApiProviders;
  signal?: AbortSignal;
}

/** cwd-bound services. Injected stores stay on the runtime factory and are not returned. */
export type CreateAgentSessionServicesOptions = StoreOptions & {
  execCommand?: import("./extensions.mjs").ExecCommand;
  cwd: string;
  agentDir?: string;
  modelRuntime?: ModelRuntime;
  modelRuntimeSignal?: AbortSignal;
  configValues?: ConfigValues;
  signal?: AbortSignal;
  modelsPath?: AbsoluteModelsJsonPath | null;
  allowModelNetwork?: false;
  credentials?: RuntimeCredentialStore;
  apiProviders?: RuntimeApiProviders;
}
export interface AgentSessionServices {
  cwd: string;
  agentDir: string;
  modelRuntime: ModelRuntime;
  settingsManager: unknown;
  resourceLoader: unknown;
  diagnostics: readonly { type: "info" | "warning" | "error"; message: string }[];
}

export interface RuntimeAuthCheck { type: "api_key" | "oauth"; source?: string }
export interface RuntimeRefreshOptions { allowNetwork?: boolean; providers?: readonly string[]; signal?: AbortSignal }
export interface RuntimeRefreshResult { aborted: boolean; errors: Map<string, Error> }
export interface RuntimeAuthOptions { signal?: AbortSignal }
export interface RuntimeAuthOverrides extends RuntimeAuthOptions {
  apiKey?: string;
  env?: Record<string, string>;
  minOAuthValidityMs?: number;
}
export interface RuntimeAuthInteraction extends RuntimeAuthOptions {
  prompt(request: { type: string; message: string }): Promise<string> | string;
  notify(event: { type: string; message?: string; url?: string }): void;
  catchRedirect?(request: { accepts: { type: string }; state?: string; signal: AbortSignal }):
    Promise<{ uri: string; wait(): Promise<string> } | undefined>;
}
export interface RuntimeLoginOptions { getDeviceId?: () => string; agentName?: string }
export interface RuntimeModelAuth {
  apiKey?: string;
  headers?: Record<string, string | null>;
  baseUrl?: string;
}
export interface RuntimeAuthResult {
  auth: RuntimeModelAuth;
  env?: Record<string, string>;
  source?: string;
}
export interface RuntimeResolveOptions {
  reason: ModelRouteReason; thinkingLevel: ModelRoute["thinkingLevel"];
  signal?: AbortSignal; failed?: AssistantMessage; state?: unknown;
}
export interface RuntimeRequestTransforms {
  transformHeaders?: (
    headers: Record<string, string | null>,
  ) => Record<string, string | null> | Promise<Record<string, string | null>>;
}
export type RuntimeStreamOptions = SimpleStreamOptions & RuntimeRequestTransforms;
export interface RuntimeDeferredFetchOptions extends RuntimeAuthOverrides, RuntimeRequestTransforms {
  wait?: number; headers?: Record<string, string | null>; timeoutMs?: number; maxRetries?: number;
}
export interface RuntimeDeferredCancelOptions extends RuntimeAuthOverrides, RuntimeRequestTransforms {
  headers?: Record<string, string | null>; timeoutMs?: number; maxRetries?: number;
}
export interface RuntimeImagesOptions extends ProviderImagesOptions {
  maxRetryDelayMs?: number;
}
export interface RuntimeClassifyOptions extends ProviderClassifyOptions {
  maxRetryDelayMs?: number;
}
export type RuntimeCatalogModel = Model | ImageModel | ClassifierModel;

/**
 * Auth callbacks see an offline context: env() is null unless a request-scoped override
 * supplied that name, and fileExists() is always false. Process env is never read.
 */
export interface OfflineAuthContext {
  env(name: string): Promise<string | null>;
  fileExists(path: string): Promise<false>;
}
export interface NativeRuntimeProvider extends NativeProvider {
  api?: string;
  filterModels?(models: readonly Model[], credential: RuntimeCredential | undefined): readonly Model[];
  filterAllModels?(
    models: readonly RuntimeCatalogModel[], credential: RuntimeCredential | undefined,
  ): readonly RuntimeCatalogModel[];
  getAuth?(
    providerOrModel: string | RuntimeCatalogModel,
    overrides?: RuntimeAuthOverrides,
  ): RuntimeAuthResult | undefined | Promise<RuntimeAuthResult | undefined>;
  auth?: {
    apiKey?: {
      name?: string;
      login?(interaction: RuntimeAuthInteraction, options?: RuntimeLoginOptions):
        | RuntimeCredential
        | Promise<RuntimeCredential>;
      check?(request: { ctx: OfflineAuthContext; credential?: RuntimeApiKeyCredential; signal?: AbortSignal }):
        | RuntimeAuthCheck
        | Promise<RuntimeAuthCheck | undefined>
        | undefined;
      resolve?(request: {
        ctx: OfflineAuthContext;
        credential?: RuntimeApiKeyCredential;
        signal?: AbortSignal;
      }):
        | RuntimeAuthResult
        | Promise<RuntimeAuthResult | undefined>
        | undefined;
    };
    oauth?: {
      name?: string;
      isSubscription?: boolean;
      login?(interaction: RuntimeAuthInteraction, options?: RuntimeLoginOptions): Promise<RuntimeCredential> | RuntimeCredential;
      refresh?(credential: RuntimeOAuthCredential, signal: AbortSignal): Promise<RuntimeOAuthCredential> | RuntimeOAuthCredential;
      toAuth?(credential: RuntimeOAuthCredential): Promise<RuntimeModelAuth> | RuntimeModelAuth;
    };
  };
}

export interface RuntimeProvider {
  id: string; name?: string; baseUrl?: string;
  headers?: Record<string, string | null>;
  auth?: NativeRuntimeProvider["auth"];
  getModels?: () => readonly Model[];
  getAllModels?: () => readonly RuntimeCatalogModel[];
  getModelsOfType?: (type: ModelType) => readonly RuntimeCatalogModel[];
  getDefaultModelId?: () => string | undefined;
  stream?: NativeProvider["stream"]; streamSimple?: NativeProvider["streamSimple"];
  generateImages?: GenerateImagesFn; classify?: ClassifyFn;
  fetchDeferred?: NativeProvider["fetchDeferred"]; cancelDeferred?: NativeProvider["cancelDeferred"];
}

export type RuntimeStreamContext = TranscriptContext | readonly Message[] | {
  messages?: readonly Message[]; systemPrompt?: string; tools?: unknown;
};

export declare class ModelRuntime {
  private constructor();
  static create(options?: CreateModelRuntimeOptions): Promise<ModelRuntime>;

  registerProvider(provider: NativeRuntimeProvider): void;
  registerProvider(name: string, config: ProviderConfig): void;
  registerNativeProvider(provider: NativeRuntimeProvider): void;
  unregisterProvider(providerId: string): void;
  registerVirtualModel<TState = unknown>(definition: VirtualModelDefinition<TState>): void;
  unregisterVirtualModel(provider: string, id: string): void;

  getProvider(providerId: string): RuntimeProvider | undefined;
  getProviders(): RuntimeProvider[];
  getRegisteredNativeProvider(providerId: string): NativeRuntimeProvider | undefined;
  getRegisteredProviderConfig(providerId: string): ProviderConfig | undefined;
  getProviderAuthStatus(providerId: string): import("./model-registry.mjs").AuthStatus;
  getCompatibilityRequestConfig(model: RuntimeCatalogModel): {
    headers?: Record<string, string>; authHeader: boolean;
  };
  getRegisteredProviderIds(): string[];

  getModel(provider: string, id: string): Model | undefined;
  getModels(provider?: string): Model[];
  getPhysicalModel(provider: string, id: string): Model | undefined;
  getAvailableSnapshot(): Model[];
  getAvailable(provider?: string, options?: RuntimeAuthOptions): Promise<Model[]>;
  getModelsOfType(type: "chat", provider?: string): Model[];
  getModelsOfType(type: "image", provider?: string): ImageModel[];
  getModelsOfType(type: "classifier", provider?: string): ClassifierModel[];
  getModelsOfType(type: ModelType, provider?: string): RuntimeCatalogModel[];
  getModelOfType(type: "chat", provider: string, id: string): Model | undefined;
  getModelOfType(type: "image", provider: string, id: string): ImageModel | undefined;
  getModelOfType(type: "classifier", provider: string, id: string): ClassifierModel | undefined;
  getAllModels(provider?: string): RuntimeCatalogModel[];
  getAllAvailable(provider?: string, options?: RuntimeAuthOptions): Promise<RuntimeCatalogModel[]>;
  getAvailableOfType(type: "chat", provider?: string, options?: RuntimeAuthOptions): Promise<Model[]>;
  getAvailableOfType(type: "image", provider?: string, options?: RuntimeAuthOptions): Promise<ImageModel[]>;
  getAvailableOfType(type: "classifier", provider?: string, options?: RuntimeAuthOptions): Promise<ClassifierModel[]>;
  generateImages(model: ImageModel, context: ImagesContext, options?: RuntimeImagesOptions): Promise<AssistantImages>;
  classify(model: ClassifierModel, context: ClassifierContext, options?: RuntimeClassifyOptions): Promise<ClassifierResult>;
  hasConfiguredAuth(providerId: string): boolean;
  checkAuth(providerId: string, options?: RuntimeAuthOptions): Promise<RuntimeAuthCheck | undefined>;
  getAuth(providerId: string, overrides?: RuntimeAuthOverrides): Promise<RuntimeAuthResult | undefined>;
  getAuth(model: RuntimeCatalogModel, overrides?: RuntimeAuthOverrides): Promise<RuntimeAuthResult | undefined>;
  resolveModel(model: Model, messages: readonly Message[], options: RuntimeResolveOptions): Promise<ModelRoute>;
  isUsingOAuth(providerId: string): boolean;
  isUsingSubscription(providerId: string): boolean;
  getError(): string | undefined;

  login(
    providerId: string, type: "api_key" | "oauth", interaction: RuntimeAuthInteraction, options?: RuntimeLoginOptions,
  ): Promise<RuntimeCredential>;
  logout(providerId: string, options?: RuntimeAuthOptions): Promise<void>;
  setRuntimeApiKey(providerId: string, apiKey: string, options?: RuntimeAuthOptions): Promise<void>;
  removeRuntimeApiKey(providerId: string, options?: RuntimeAuthOptions): Promise<void>;

  stream(model: Model, context: RuntimeStreamContext, options?: RuntimeStreamOptions): AssistantMessageSource;
  streamSimple(model: Model, context: RuntimeStreamContext, options?: RuntimeStreamOptions): AssistantMessageSource;
  complete(model: Model, context: RuntimeStreamContext, options?: RuntimeStreamOptions): Promise<AssistantMessage>;
  completeSimple(model: Model, context: RuntimeStreamContext, options?: RuntimeStreamOptions): Promise<AssistantMessage>;
  streamDeferred(model: Model, handle: DeferredHandle, options?: RuntimeDeferredFetchOptions): AssistantMessageSource;
  fetchDeferred(model: Model, handle: DeferredHandle, options?: RuntimeDeferredFetchOptions): Promise<AssistantMessage>;
  cancelDeferred(model: Model, handle: DeferredHandle, options?: RuntimeDeferredCancelOptions): Promise<void>;

  refresh(options?: RuntimeRefreshOptions): Promise<RuntimeRefreshResult>;
  close(): Promise<void>;
  settleCredentialWrites(): Promise<void>;
  dispose(): Promise<void>;
}
