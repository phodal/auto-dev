// Mixed tests only. Pi supplies provider definitions and the tests inject their
// own credential stores. Resolution, catalog composition and dispatch stay in Kotlin.
import { ModelRuntime as Runtime } from "../coding-agent/js/model-runtime.mjs";
import { getClassifierApiProvider, getImagesApiProvider } from "@earendil-works/pi-ai/compat";
import { builtinProviders, googleAiUltraProvider } from "@earendil-works/pi-ai/providers/all";
import { PI_GOOGLE_AI_ULTRA_CLIENT } from "../../build/pi-reference/packages/coding-agent/src/core/client-identity.ts";

export class ModelRuntime extends Runtime {
  static async create(options = {}) {
    const runtime = await super.create({
      ...options,
      apiProviders: options.apiProviders ?? { getImagesApiProvider, getClassifierApiProvider },
    });
    for (const provider of [...builtinProviders(), googleAiUltraProvider(PI_GOOGLE_AI_ULTRA_CLIENT)]) {
      runtime.registerNativeProvider(provider);
    }
    await runtime.refresh({ allowNetwork: false, signal: options.signal });
    return runtime;
  }
}
