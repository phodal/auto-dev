import type {
  AssistantMessage, AssistantMessageSource, Model, SimpleStreamOptions, TranscriptContext,
} from "../../agent/js/index.mjs";
import type {
  AssistantImages, ClassifierContext, ClassifierModel, ClassifierResult,
  ImageModel, ImagesContext, ModelType, ProviderConfig,
} from "./extensions.mjs";
import type {
  ModelRuntime, NativeRuntimeProvider, RuntimeAuthResult, RuntimeClassifyOptions, RuntimeImagesOptions,
  RuntimeRefreshOptions, RuntimeRefreshResult,
} from "./model-runtime.mjs";
import type { VirtualModelDefinition } from "./virtual-models.mjs";

export type { ProviderConfig as ProviderConfigInput };

export type ResolvedRequestAuth =
  | {
    ok: true;
    apiKey?: string;
    headers?: Record<string, string | null>;
    baseUrl?: string;
    env?: Record<string, string>;
  }
  | { ok: false; error: string };

export type AuthStatus = {
  configured: boolean;
  source?: "stored" | "runtime" | "environment" | "fallback" | "models_json_key" | "models_json_command";
  label?: string;
};

type CatalogModel<T extends ModelType> =
  T extends "chat" ? Model : T extends "image" ? ImageModel : ClassifierModel;

/** Clear the specified host cache. API key lookup itself never caches command results. */
export declare function clearApiKeyCache(configValues?: import("./config-values.mjs").ConfigValues): void;

/**
 * Public compatibility facade. Construction requires a ModelRuntime.
 * Missing Kotlin fails in the adapter. Disk catalogs, process env and command keys stay on the runtime.
 */
export declare class ModelRegistry {
  constructor(runtime: ModelRuntime);
  refresh(options?: RuntimeRefreshOptions): Promise<RuntimeRefreshResult>;
  getError(): string | undefined;
  getAll(): Model[];
  getAvailable(): Model[];
  find(provider: string, modelId: string): Model | undefined;
  findOfType<T extends ModelType>(type: T, provider: string, modelId: string): CatalogModel<T> | undefined;
  hasConfiguredAuth(model: Model): boolean;
  getApiKeyAndHeaders(model: Model): Promise<ResolvedRequestAuth>;
  getProviderAuthStatus(provider: string): AuthStatus;
  getProvider(provider: string): ReturnType<ModelRuntime["getProvider"]>;
  stream(model: Model, context: TranscriptContext, options?: SimpleStreamOptions): AssistantMessageSource;
  streamSimple(model: Model, context: TranscriptContext, options?: SimpleStreamOptions): AssistantMessageSource;
  complete(model: Model, context: TranscriptContext, options?: SimpleStreamOptions): Promise<AssistantMessage>;
  getModelsOfType<T extends ModelType>(type: T, provider?: string): CatalogModel<T>[];
  getAvailableOfType<T extends ModelType>(
    type: T, provider?: string, options?: { signal?: AbortSignal },
  ): Promise<CatalogModel<T>[]>;
  getModelOfType<T extends ModelType>(type: T, provider: string, modelId: string): CatalogModel<T> | undefined;
  classify(model: ClassifierModel, context: ClassifierContext, options?: RuntimeClassifyOptions): Promise<ClassifierResult>;
  generateImages(model: ImageModel, context: ImagesContext, options?: RuntimeImagesOptions): Promise<AssistantImages>;
  getProviderDisplayName(provider: string): string;
  getProviderAuth(provider: string): Promise<RuntimeAuthResult | undefined>;
  getApiKeyForProvider(provider: string): Promise<string | undefined>;
  isUsingOAuth(model: Model): boolean;
  registerProvider(provider: NativeRuntimeProvider): void;
  registerProvider(providerName: string, config: ProviderConfig): void;
  unregisterProvider(providerName: string): void;
  registerVirtualModel(definition: VirtualModelDefinition): void;
  unregisterVirtualModel(providerName: string, id: string): void;
  getRegisteredProviderConfig(providerName: string): ProviderConfig | undefined;
  getRegisteredNativeProvider(providerName: string): NativeRuntimeProvider | undefined;
  getRegisteredProviderIds(): string[];
}
