import type { ExtensionAPI, ExtensionImporter } from "./extensions.mjs";
export * from "./extensions.mjs";
export declare function createExtensionImporter(importer: ExtensionImporter): (source: string, api: ExtensionAPI) => Promise<void>;
