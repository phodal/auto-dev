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
