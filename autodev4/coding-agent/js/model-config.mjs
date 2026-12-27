import * as kotlin from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

const MAX_CATALOG_BYTES = 1_048_576;
const READ_CHUNK_BYTES = 64 * 1024;

function requireKotlin() {
  if (typeof kotlin.jsParseModelConfig !== "function" || typeof kotlin.jsEmptyModelConfig !== "function"
    || typeof kotlin.jsCatalogPath !== "function" || typeof kotlin.jsCatalogFilePath !== "function") {
    throw new Error("Compiled Kotlin model config is required");
  }
}

async function nodeFs() {
  try {
    const fs = await import("node:fs/promises");
    const { constants } = await import("node:fs");
    return { fs, constants };
  } catch {
    throw new Error("Model catalog files require Node filesystem access");
  }
}

function failed(message) {
  if (typeof kotlin.jsFailedModelConfig !== "function") {
    throw new Error("Compiled Kotlin model config is required");
  }
  return new ModelConfig(kotlin.jsFailedModelConfig(message));
}

function loadError(modelsPath, error) {
  return `Failed to load models.json: ${error?.message ?? error}\n\nFile: ${modelsPath}`;
}

async function readCatalog(modelsPath) {
  const { fs, constants } = await nodeFs();
  const nofollow = constants.O_NOFOLLOW;
  if (!nofollow) throw new Error("O_NOFOLLOW is required to read modelsPath");
  const flags = constants.O_RDONLY | nofollow | (constants.O_NONBLOCK ?? 0);
  let handle;
  try {
    handle = await fs.open(modelsPath, flags);
  } catch (error) {
    if (error?.code === "ENOENT") return { missing: true };
    if (error?.code === "ELOOP") throw new Error("modelsPath must not be a symbolic link");
    return { error: loadError(modelsPath, error) };
  }
  try {
    const stat = await handle.stat();
    if (stat.isDirectory()) {
      throw Object.assign(new Error("modelsPath must be a regular file, received a directory"), { code: "EISDIR" });
    }
    if (!stat.isFile()) throw new Error("modelsPath must be a regular file");
    requireKotlin();
    kotlin.jsCatalogFilePath(modelsPath);
    const chunks = [];
    let total = 0;
    const buffer = Buffer.alloc(READ_CHUNK_BYTES);
    while (true) {
      const { bytesRead } = await handle.read(buffer, 0, buffer.length, null);
      if (bytesRead === 0) break;
      total += bytesRead;
      if (total > MAX_CATALOG_BYTES) throw new Error("models.json exceeds the size limit");
      chunks.push(Buffer.from(buffer.subarray(0, bytesRead)));
    }
    return { text: Buffer.concat(chunks, total).toString("utf8") };
  } finally {
    await handle.close();
  }
}

export class ModelConfig {
  constructor(inner) {
    requireKotlin();
    this.inner = inner ?? kotlin.jsEmptyModelConfig();
  }

  static async load(modelsJsonPath, configValues) {
    if (modelsJsonPath == null) {
      requireKotlin();
      return new ModelConfig(kotlin.jsEmptyModelConfig());
    }
    requireKotlin();
    kotlin.jsCatalogPath(modelsJsonPath);
    const loaded = await readCatalog(modelsJsonPath);
    requireKotlin();
    if (loaded.missing) {
      kotlin.jsCatalogFilePath(modelsJsonPath);
      return new ModelConfig(kotlin.jsEmptyModelConfig());
    }
    if (loaded.error) return failed(loaded.error);
    return new ModelConfig(kotlin.jsParseModelConfig(loaded.text, modelsJsonPath, configValues));
  }

  getProvider(providerId) {
    return this.inner.getProvider(providerId);
  }

  getProviderIds() {
    return this.inner.getProviderIds();
  }

  getError() {
    const error = this.inner.getError();
    return error == null ? undefined : error;
  }
}

export async function loadModelsConfig(modelsPath, configValues) {
  return ModelConfig.load(modelsPath, configValues);
}

// Pi can keep running without a catalog. A directory is never searched for a replacement file.
export async function loadRuntimeCatalog(modelsPath, configValues) {
  try {
    return await ModelConfig.load(modelsPath, configValues);
  } catch (error) {
    if (error?.code !== "EISDIR") throw error;
    return failed(loadError(modelsPath, error));
  }
}
