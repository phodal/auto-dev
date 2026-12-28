import { configValues } from "./config-values.mjs";
import { ModelRuntime as ProviderRuntime } from "./model-providers.mjs";
import { clearApiKeyCache as clearCache } from "../coding-agent/js/model-registry.mjs";
export { ModelRegistry } from "../coding-agent/js/model-registry.mjs";

export function clearApiKeyCache() {
  clearCache(configValues);
}

export class ModelRuntime extends ProviderRuntime {
  static async create(options = {}) {
    return super.create({ ...options, configValues });
  }
}
