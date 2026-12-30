import type { ExtensionAPI, ExtensionPath } from "./browser.mjs";
export * from "./browser.mjs";

/** Load a trusted local .js or .mjs ES module. Relative paths resolve against cwd when it is given. */
export declare function loadExtensionModule(path: ExtensionPath, api: ExtensionAPI, cwd?: string): Promise<void>;
