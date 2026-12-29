import {
  DefaultPackageManager, type PackageManagerSettings, type PackageManagerHost,
} from "../../coding-agent/js/package-manager.mjs";

const files: Record<"global" | "project", unknown[]> = { global: [], project: [] };
const settings: PackageManagerSettings = {
  isProjectTrusted: () => false,
  getGlobalSettings: () => ({ packages: files.global }),
  editPackages(scope, edit) {
    if (scope === "project") return false;
    files[scope] = edit(files[scope]);
    return true;
  },
};

const host: Partial<PackageManagerHost> = {
  async installPackage({ scope }) { return "/cache/" + scope; },
  async updatePackage({ scope }) {
    if (scope === "user") return "/cache/new";
  },
};
const pm = new DefaultPackageManager({ cwd: "/workspace", agentDir: "/agent", settingsManager: settings }, host);
const changed: boolean = pm.addSourceToSettings("npm:example");
const saved: Promise<void> = pm.installAndPersist("npm:example@^1");
const restored: string | undefined = pm.getInstalledPath("npm:example@^1", "user");
// @ts-expect-error Package edits apply to settings layers, not transient installs.
settings.editPackages?.("temporary", rows => rows);
// @ts-expect-error The lock cannot span a deferred JS edit.
settings.editPackages?.("global", async rows => rows);
// @ts-expect-error The host returns an absolute path or a void update.
host.updatePackage = () => 1;
