import { extensionApi } from "./extensions-core.mjs";

export { createExtensionRuntime, ExtensionRunner, emitProjectTrustEvent, emitSessionShutdownEvent } from "./extensions-core.mjs";
export { createExtensionImporter } from "./extension-importer.mjs";
export const { loadExtensionFromFactory, loadExtensions, createExtensionResourceLoader } = extensionApi();
