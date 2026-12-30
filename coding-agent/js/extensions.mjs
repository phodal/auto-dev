import { extensionApi } from "./extensions-core.mjs";
import { loadExtensionModule } from "./extension-importer-node.mjs";

export { createExtensionRuntime, ExtensionRunner, emitProjectTrustEvent, emitSessionShutdownEvent } from "./extensions-core.mjs";
export const { loadExtensionFromFactory, loadExtensions, createExtensionResourceLoader } = extensionApi(loadExtensionModule);
