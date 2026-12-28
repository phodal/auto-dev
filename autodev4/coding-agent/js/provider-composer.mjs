import * as kotlin from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

export function composeModelProvider(providerId, base, modelConfig, extension) {
  if (typeof kotlin.jsComposeModelProvider !== "function") {
    throw new Error("Compiled Kotlin composeModelProvider is required");
  }
  return kotlin.jsComposeModelProvider(providerId, base, modelConfig, extension);
}
