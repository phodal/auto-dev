import * as sdk from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

if (typeof sdk.JsModelRegistry !== "function") {
  throw new Error("Compiled Kotlin ModelRegistry is required");
}
if (typeof sdk.jsClearApiKeyCache !== "function") {
  throw new Error("Compiled Kotlin clearApiKeyCache is required");
}

export const ModelRegistry = sdk.JsModelRegistry;
export const clearApiKeyCache = sdk.jsClearApiKeyCache;
