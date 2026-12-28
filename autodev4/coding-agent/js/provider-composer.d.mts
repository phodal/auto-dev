import type { NativeProvider, ProviderConfig } from "./extensions.mjs";
import type { ModelConfig } from "./model-config.mjs";
import type { RuntimeProvider } from "./model-runtime.mjs";

/**
 * Compose a native provider, a models.json snapshot and an extension overlay.
 * Catalog models upsert by type and id. Extension models replace the list.
 * Missing Kotlin compose fails in the adapter.
 */
export declare function composeModelProvider(
  providerId: string,
  base?: NativeProvider,
  modelConfig?: ModelConfig,
  extension?: ProviderConfig,
): RuntimeProvider;
