import { JsModelRuntime } from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

export class CredentialSynchronizationError extends Error {
  constructor(providerId, operation, credential, options = {}) {
    super(`Credential ${operation} committed for ${providerId}, but local synchronization failed`, options);
    this.name = "CredentialSynchronizationError";
    this.providerId = providerId;
    this.operation = operation;
    Object.defineProperty(this, "credential", {
      value: credential,
      enumerable: false,
      configurable: true,
    });
  }
}

function typed(error) {
  if (error?.name === "CredentialSynchronizationError" && !(error instanceof CredentialSynchronizationError)) {
    throw new CredentialSynchronizationError(error.providerId, error.operation, error.credential, {
      cause: error.cause ?? error,
    });
  }
  throw error;
}

export class ModelRuntime extends JsModelRuntime {
  static async create(options = {}) {
    const next = { ...options };
    const modelsPath = options.modelsPath;
    if (modelsPath != null) {
      const loader = await import("./model-config.mjs");
      if (typeof loader.loadRuntimeCatalog !== "function") throw new Error("Model catalog loader is missing");
      const { configValues } = next;
      next.modelsConfig = await loader.loadRuntimeCatalog(modelsPath, configValues);
      next.catalogLoader = () => loader.loadRuntimeCatalog(modelsPath, configValues);
    }
    const runtime = new this(next);
    if (typeof runtime.startup !== "function") throw new Error("Kotlin ModelRuntime.startup is missing");
    if (typeof runtime.refresh !== "function") throw new Error("Kotlin ModelRuntime.refresh is missing");
    await runtime.startup();
    return runtime;
  }

  login(providerId, type, interaction, options) {
    return Promise.resolve(super.login(providerId, type, interaction, options)).catch(typed);
  }

  logout(providerId, options) {
    return Promise.resolve(super.logout(providerId, options)).catch(typed);
  }

  setRuntimeApiKey(providerId, apiKey, options) {
    return Promise.resolve(super.setRuntimeApiKey(providerId, apiKey, options)).catch(typed);
  }

  removeRuntimeApiKey(providerId, options) {
    return Promise.resolve(super.removeRuntimeApiKey(providerId, options)).catch(typed);
  }
}
