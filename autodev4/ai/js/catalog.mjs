import { JsModelCatalog, jsCalculateCost } from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";

export {
  jsGetModelType as getModelType,
  jsIsModelType as isModelType,
  jsGetSupportedThinkingLevels as getSupportedThinkingLevels,
  jsSupportsXHigh as supportsXHigh,
  jsClampThinkingLevel as clampThinkingLevel,
  jsModelsAreEqual as modelsAreEqual,
} from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";

/** Accept provider-keyed model arrays or provider-keyed records keyed by model ID. */
export function createModelCatalog(...sources) {
  const grouped = Object.create(null);
  for (const source of sources) {
    for (const [provider, models] of Object.entries(source)) {
      (grouped[provider] ??= []).push(...Object.values(models));
    }
  }
  return new JsModelCatalog(grouped);
}

let catalog = createModelCatalog();

export function injectModelCatalog(...sources) {
  catalog = createModelCatalog(...sources);
  return catalog;
}

export const getProviders = () => catalog.getProviders();
export const getModels = (provider) => catalog.getModels(provider ?? null);
export const getAllModels = (provider) => catalog.getAllModels(provider ?? null);
export const getModelsOfType = (type, provider) => catalog.getModelsOfType(type, provider ?? null);
export const getModel = (provider, id) => catalog.getModel(provider, id);
export const getModelOfType = (type, provider, id) => catalog.getModelOfType(type, provider, id);

export function calculateCost(model, usage) {
  const cost = jsCalculateCost(model, usage);
  return Object.assign(usage.cost ??= {}, cost);
}
