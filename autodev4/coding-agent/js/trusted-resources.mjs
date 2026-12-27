/** Node filesystem access and executable local modules require an explicit trusted host. */
import * as fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";
import { JsDefaultResourceLoader, jsLoadProjectContextFiles } from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { resolvePath } from "./paths.mjs";
import { readLooseGitObject } from "./loose-git-object.mjs";
import { getResourcePathKey, loadSkills, loadPromptTemplates } from "./resources.mjs";
import { SettingsManager } from "./settings.mjs";
import { clearExtensionCache, loadExtensionsCached } from "./trusted-extensions.mjs";

const host = { fs, path, fileURLToPath, platform: process.platform, resolvePath, readLooseGitObject,
  getResourcePathKey, loadSkills, loadPromptTemplates, clearCache: clearExtensionCache };

function locations(options) {
  if (!options?.cwd || !options.agentDir) throw new TypeError("Explicit cwd and agentDir are required");
  return { cwd: path.resolve(options.cwd), agentDir: path.resolve(options.agentDir) };
}

export function loadProjectContextFiles(options) {
  return jsLoadProjectContextFiles(locations(options), host);
}

export class DefaultResourceLoader extends JsDefaultResourceLoader {
  constructor(options, capabilities = {}) {
    const { cwd, agentDir } = locations(options);
    const settingsManager = options.settingsManager ?? SettingsManager.create(cwd, agentDir, {
      projectDirName: ".pi", projectTrusted: options.projectTrusted === true,
    });
    const { sdkImport, typeboxUrl, importer } = options;
    super({ ...options, cwd, agentDir, settingsManager }, {
      ...host,
      createPackageManager: capabilities.createPackageManager,
      installPackage: capabilities.installPackage,
      execCommand: capabilities.execCommand,
      loadFiles: (paths, root, settings) =>
        loadExtensionsCached(paths, root, { ...settings, sdkImport, typeboxUrl, importer }),
    });
  }
}
