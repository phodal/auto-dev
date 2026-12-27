import {
  DefaultResourceLoader, loadProjectContextFiles,
  type ProjectContextFile, type ResolvedResourcePaths, type ResourcePackageInstallRequest,
  type ResourcePackageManager, type ResourcePackageManagerRequest, type ResourceScope,
  type ResourceSettingsManager,
  type TrustedResourceLoaderCapabilities, type TrustedResourceLoaderOptions,
} from "../../coding-agent/js/trusted-resources.mjs";

const settings: ResourceSettingsManager = {
  reload() {},
  isProjectTrusted() { return false; },
  setProjectTrusted(value) { value.valueOf(); },
  getGlobalSettings() { return {}; },
  getProjectSettings() { return {}; },
};

const emptyPaths = (): ResolvedResourcePaths => ({
  extensions: [], skills: [], prompts: [], themes: [], installFailures: [],
});

function manager(request: ResourcePackageManagerRequest): ResourcePackageManager {
  request.cwd.toUpperCase();
  request.agentDir.toUpperCase();
  request.settingsManager.isProjectTrusted();
  request.builtinExtensions.map(name => name.toUpperCase());
  return {
    resolve() { return emptyPaths(); },
    resolveExtensionSources(sources, flags) {
      sources.map(source => source.toUpperCase());
      flags?.temporary?.valueOf();
      flags?.local?.valueOf();
      return emptyPaths();
    },
    setProgressCallback(callback) {
      callback?.({ type: "start", action: "install", source: "npm:demo" });
    },
  };
}

export async function client() {
  const options = {
    cwd: "/workspace",
    agentDir: "/agent",
    settingsManager: settings,
    projectTrusted: true,
    extensionFactories: [{ name: "mcp", builtin: true, factory() {} }],
    onPackageProgress(event) {
      event.source.toUpperCase();
      event.action.toUpperCase();
    },
  } satisfies TrustedResourceLoaderOptions;
  const capabilities = {
    async installPackage(request: ResourcePackageInstallRequest) {
      const scope: ResourceScope = request.scope;
      request.source.toUpperCase();
      if (scope === "temporary" || scope === "user" || scope === "project") {
        return "/installed/" + request.source.replace(":", "-");
      }
      return "/installed/pkg";
    },
    createPackageManager: manager,
  } satisfies TrustedResourceLoaderCapabilities;
  const loader = new DefaultResourceLoader(options, capabilities);
  const local = new DefaultResourceLoader({ cwd: "/workspace", agentDir: "/agent" });
  loader.getExtensions().warnings.map(item => item.warning.toUpperCase());
  loader.getSkills().skills.map(skill => skill.filePath.toUpperCase());
  loader.getSkills().diagnostics.map(item => item.type.toUpperCase());
  loader.getPrompts().prompts.map(prompt => prompt.content.toUpperCase());
  loader.getThemes().themes.map(theme => theme.colors);
  const files: ProjectContextFile[] = loadProjectContextFiles({ cwd: "/workspace", agentDir: "/agent" });
  files.map(file => file.content.toUpperCase());
  await loader.reload({ resolveProjectTrust: async ({ extensionsResult }) => extensionsResult.extensions.length >= 0 });
  await loader.loadProjectTrustExtensions();
  loader.extendResources({
    skillPaths: [{ path: "/agent/skills/demo/SKILL.md", metadata: { source: "cli", scope: "temporary", origin: "top-level" } }],
  });
  await loader.dispose();
  await local.dispose();
  return { loader, files };
}

export function checkContracts(
  loader: DefaultResourceLoader,
  capabilities: TrustedResourceLoaderCapabilities,
) {
  new DefaultResourceLoader({ cwd: "/workspace", agentDir: "/agent" }, {});
  new DefaultResourceLoader({ cwd: "/workspace", agentDir: "/agent" }, capabilities);
  loadProjectContextFiles({ cwd: "/workspace", agentDir: "/agent" });
  loader.getExtensions().warnings.map(item => item.path);
  // @ts-expect-error cwd and agentDir are required.
  new DefaultResourceLoader({ agentDir: "/agent" });
  // @ts-expect-error cwd and agentDir are required.
  new DefaultResourceLoader({ cwd: "/workspace" });
  // @ts-expect-error Capabilities are the second constructor argument.
  new DefaultResourceLoader({ cwd: "/workspace", agentDir: "/agent", installPackage: async () => "/installed/pkg" });
  // @ts-expect-error installPackage receives { source, scope }, not a bare source string.
  new DefaultResourceLoader({ cwd: "/workspace", agentDir: "/agent" }, { installPackage: async (source: string) => source });
  // @ts-expect-error installPackage must return an installed directory string.
  new DefaultResourceLoader({ cwd: "/workspace", agentDir: "/agent" }, { installPackage: async () => 1 });
  // @ts-expect-error installPackage request scope is a closed set.
  const badScope: ResourcePackageInstallRequest = { source: "npm:demo", scope: "global" };
  // @ts-expect-error installPackage request requires scope.
  const missingScope: ResourcePackageInstallRequest = { source: "npm:demo" };
  new DefaultResourceLoader({ cwd: "/workspace", agentDir: "/agent" }, {
    // @ts-expect-error createPackageManager must return resolve and resolveExtensionSources.
    createPackageManager: () => ({ resolve: async () => emptyPaths() }),
  });
  new DefaultResourceLoader({ cwd: "/workspace", agentDir: "/agent" }, {
    createPackageManager: request => {
      request.builtinExtensions.map(name => name);
      request.settingsManager.reload();
      // @ts-expect-error Package manager requests always include builtinExtensions.
      request.missingBuiltins;
      return manager(request);
    },
  });
  const incomplete: ResourcePackageManager = {
    // @ts-expect-error resolve must return extensions, skills, prompts and themes.
    resolve: () => ({ extensions: [] }),
    resolveExtensionSources: () => emptyPaths(),
  };
  new DefaultResourceLoader({ cwd: "/workspace", agentDir: "/agent" }, { createPackageManager: () => incomplete });
  // @ts-expect-error Built-in factories require a name.
  const unnamed: TrustedResourceLoaderOptions = { cwd: "/workspace", agentDir: "/agent", extensionFactories: [{ builtin: true, factory() {} }] };
  // @ts-expect-error Diagnostic types do not include info.
  loader.getSkills().diagnostics[0]!.type = "info";
  // @ts-expect-error loadProjectContextFiles requires cwd and agentDir.
  loadProjectContextFiles({ cwd: "/workspace" });
  return { badScope, missingScope, unnamed };
}
