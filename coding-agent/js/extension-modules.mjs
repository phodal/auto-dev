// A host-supplied importer (e.g. a browser bundle map) owns resolution and caching.
// The host also owns grants, registration, rollback and disposal.
export function createExtensionImporter(importer) {
  if (typeof importer !== "function") throw new TypeError("Expected an extension importer");
  return async (source, api) => {
    const factory = (await importer(source))?.default;
    if (typeof factory !== "function") {
      throw new TypeError(`Extension ${source} must export a default factory function`);
    }
    const dispose = await factory(api);
    if (typeof dispose === "function") await api.onDispose(dispose);
  };
}

function localPath(entry, fileURLToPath) {
  const invalid = () => new TypeError("Expected a local extension file path or file: URL");
  if (typeof entry === "string") {
    if (!entry.trim() || /[\x00-\x1f]/.test(entry)) throw invalid();
    if (/^file:\//i.test(entry)) entry = new URL(entry);
    else if (/^\s*[a-z][\w+.-]*:/i.test(entry) && !/^[a-z]:[\\/](?![\\/])/i.test(entry)) throw invalid();
  }
  if (entry instanceof URL) {
    if (entry.protocol !== "file:" || entry.host || entry.search || entry.hash) throw invalid();
    entry = fileURLToPath(entry);
  }
  if (typeof entry !== "string" || /^[\\/]{2}/.test(entry) || entry.includes("\0")) throw invalid();
  return entry;
}

function checkSuffix(path) {
  if (!/\.m?js$/.test(path)) throw new TypeError(`Expected a .mjs or .js extension file: ${path}`);
}

async function importEntry(url) {
  if (!url.pathname.endsWith(".js")) return import(url.href);

  // Node can expose module.exports as a callable default. Check the actual
  // format before evaluation, only for this unique entry, never its dependencies.
  const { registerHooks } = await import("node:module");
  let hook = registerHooks({
    load(id, context, next) {
      const result = next(id, context);
      if (id !== url.href) return result;
      // Remove the process-wide hook before linking or awaiting top-level code.
      hook.deregister();
      hook = undefined;
      if (result.format !== "module") {
        throw new TypeError("Expected an ES module. Use .mjs or a module package");
      }
      return result;
    },
  });
  try {
    return await import(url.href);
  } finally {
    hook?.deregister();
  }
}

async function importLocal(entry, cwd) {
  const [{ realpath, stat }, { fileURLToPath, pathToFileURL }] = await Promise.all([
    import("node:fs/promises"), import("node:url"),
  ]);
  const name = localPath(entry, fileURLToPath);
  const path = cwd === undefined ? name : (await import("node:path")).resolve(cwd, name);
  checkSuffix(path);
  const resolved = await realpath(path);
  checkSuffix(resolved);
  if (!(await stat(resolved)).isFile()) throw new TypeError(`Expected a regular extension file: ${path}`);

  // Each import gets a fresh entry even on coarse filesystems. Node retains
  // these module records and shares ordinary dependency URLs across reloads.
  const url = pathToFileURL(resolved);
  url.searchParams.set("autodev", crypto.randomUUID());
  try {
    return await importEntry(url);
  } catch (cause) {
    throw new Error(`Failed to import extension ${path}: ${cause?.message ?? cause}`, { cause });
  }
}

// Explicitly trusted files only. This runs in-process with full Node privileges.
export async function loadExtensionModule(path, api, cwd) {
  return createExtensionImporter(entry => importLocal(entry, cwd))(path, api);
}
