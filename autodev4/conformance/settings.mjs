import { homedir } from "node:os";
import { join } from "node:path";
import { SettingsManager as PortableSettings, FileSettingsStorage as Files } from "../coding-agent/js/settings.mjs";
export * from "../coding-agent/js/settings.mjs";

// The isolated Pi host uses a trusted project and Pi paths. AutoDev defaults to an untrusted project.
export class FileSettingsStorage extends Files {
  constructor(cwd, dir = process.env.PI_CODING_AGENT_DIR ?? join(homedir(), ".pi", "agent")) {
    super(cwd, dir, ".pi");
  }
}

export class SettingsManager extends PortableSettings {
  constructor(storage, options) {
    super(storage, { projectTrusted: true, ...options });
  }
  static create(cwd, dir, options) {
    return new SettingsManager(new FileSettingsStorage(cwd, dir), options);
  }
}
