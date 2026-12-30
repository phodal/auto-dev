import { ExtensionHost as PortableExtensionHost } from "./core.mjs";
import { loadExtensionModule } from "../../coding-agent/js/extension-importer-node.mjs";

export { createExtensionImporter } from "./core.mjs";
export { loadExtensionModule };

export class ExtensionHost extends PortableExtensionHost {
  constructor(options) { super(options, loadExtensionModule); }
}
