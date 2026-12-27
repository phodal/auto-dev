import * as kotlin from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

function requireKotlin() {
  if (typeof kotlin.jsProcessLoadedFileArguments !== "function"
    || typeof kotlin.jsMissingFileMessage !== "function"
    || typeof kotlin.jsUnreadableFileMessage !== "function") {
    throw new Error("Compiled Kotlin file arguments are required");
  }
}

function requireHost(host) {
  if (host == null || typeof host !== "object") {
    throw new Error("Host file access is required");
  }
  for (const name of ["cwd", "resolveReadPath", "exists", "stat", "readFile"]) {
    if (host[name] == null || (name !== "cwd" && typeof host[name] !== "function")) {
      throw new Error("Host file access is required: cwd, resolveReadPath, exists, stat, readFile");
    }
  }
  if (typeof host.cwd !== "string") throw new Error("Host file access is required: cwd, resolveReadPath, exists, stat, readFile");
}

function reasonOf(error) {
  return error instanceof Error ? error.message : String(error);
}

function asBytes(value) {
  if (value instanceof Uint8Array) return value;
  if (value instanceof ArrayBuffer) return new Uint8Array(value);
  if (ArrayBuffer.isView(value)) return new Uint8Array(value.buffer, value.byteOffset, value.byteLength);
  throw new Error("Host readFile must return bytes");
}

/**
 * Turn CLI @file arguments into prompt text and image attachments.
 * The host must supply every filesystem operation. This adapter never reads disk
 * and never exits the process.
 */
export async function processFileArguments(fileArgs, options = {}) {
  requireKotlin();
  const host = options.host;
  requireHost(host);
  const files = [];
  for (const fileArg of fileArgs ?? []) {
    const resolved = host.resolveReadPath(fileArg, host.cwd);
    const absolutePath = typeof host.resolve === "function" ? host.resolve(resolved) : resolved;
    let present;
    try {
      present = await host.exists(absolutePath);
    } catch (error) {
      throw new Error(kotlin.jsMissingFileMessage(absolutePath), { cause: error });
    }
    if (!present) throw new Error(kotlin.jsMissingFileMessage(absolutePath));
    let stats;
    try {
      stats = await host.stat(absolutePath);
    } catch (error) {
      throw new Error(kotlin.jsUnreadableFileMessage(absolutePath, reasonOf(error)), { cause: error });
    }
    if ((stats?.size ?? 0) === 0) continue;
    let bytes;
    try {
      bytes = asBytes(await host.readFile(absolutePath));
    } catch (error) {
      throw new Error(kotlin.jsUnreadableFileMessage(absolutePath, reasonOf(error)), { cause: error });
    }
    files.push({ absolutePath, bytes });
  }
  return kotlin.jsProcessLoadedFileArguments({
    files,
    autoResizeImages: options.autoResizeImages,
    processImage: options.processImage,
  });
}

export async function processLoadedFileArguments(files, options = {}) {
  requireKotlin();
  return kotlin.jsProcessLoadedFileArguments({
    files: (files ?? []).map(file => ({ absolutePath: file.absolutePath, bytes: asBytes(file.bytes) })),
    autoResizeImages: options.autoResizeImages,
    processImage: options.processImage,
  });
}
