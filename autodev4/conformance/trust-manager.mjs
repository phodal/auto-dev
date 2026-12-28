import { createRequire } from "node:module";
import { homedir } from "node:os";
import { ProjectTrustStore as Store, hasTrustRequiringProjectResources as probe } from "../coding-agent/js/project-trust.mjs";

const require = createRequire(new URL("../../build/pi-reference/packages/coding-agent/package.json", import.meta.url));
const lockfile = require("proper-lockfile");

export class ProjectTrustStore extends Store {
  constructor(dir) { super(dir, { lockfile, host: { platform: () => process.platform } }); }
}
export function hasTrustRequiringProjectResources(cwd) {
  return probe(cwd, { homeDir: homedir() });
}
export { getProjectTrustOptions, getProjectTrustParentPath } from "../coding-agent/js/project-trust.mjs";
