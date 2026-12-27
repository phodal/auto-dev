import { constants, copyFileSync, existsSync, mkdirSync, rmSync } from "node:fs";
import { basename, parse, resolve } from "node:path";
import {
  JsAgentSessionRuntime, JsModelRuntime, jsApplyProviderRegistrations, jsInitializeSelection,
} from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createAgentSession, SessionManager } from "./index.mjs";
import { findInitialModel } from "./model-resolver.mjs";
import { getBranchSelection } from "./virtual-models.mjs";
import { pathsEqual, resolvePath } from "./paths.mjs";
export {
  JsCacheWarmer as CacheWarmer, jsFormatCacheWarmingStatus as formatCacheWarmingStatus,
  jsFormatCacheWarmingUsage as formatCacheWarmingUsage,
} from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

export class SessionImportFileNotFoundError extends Error {
  constructor(filePath) {
    super("File not found: " + filePath);
    this.name = "SessionImportFileNotFoundError";
    this.filePath = filePath;
  }
}

export class MissingSessionCwdError extends Error {
  constructor(issue) {
    super(formatMissingSessionCwdError(issue));
    this.name = "MissingSessionCwdError";
    this.issue = issue;
  }
}

export function getMissingSessionCwdIssue(manager, fallbackCwd) {
  const sessionFile = manager.getSessionFile();
  if (!sessionFile) return;
  const sessionCwd = manager.getCwd();
  if (sessionCwd && !existsSync(sessionCwd)) return { sessionFile, sessionCwd, fallbackCwd };
}

export function formatMissingSessionCwdError({ sessionFile, sessionCwd, fallbackCwd }) {
  const file = sessionFile ? "\nSession file: " + sessionFile : "";
  return "Stored session working directory does not exist: " + sessionCwd + file +
    "\nCurrent working directory: " + fallbackCwd;
}

export function assertSessionCwdExists(manager, fallbackCwd) {
  const issue = getMissingSessionCwdIssue(manager, fallbackCwd);
  if (issue) throw new MissingSessionCwdError(issue);
}

// Complete the veto checks before touching the destination. Exclusive copy protects concurrent imports.
function planImport(input, dir) {
  const source = resolvePath(input);
  if (!existsSync(source)) throw new SessionImportFileNotFoundError(source);
  if (!dir) throw new Error("Import requires a persisted session directory");
  let path = resolve(dir, basename(source));
  const stored = pathsEqual(source, path);
  const { name, ext } = parse(source);
  for (let suffix = 1; !stored && existsSync(path); suffix++) {
    path = resolve(dir, name + "-" + suffix + ext);
  }
  return {
    path,
    copy() {
      if (stored) return;
      mkdirSync(dir, { recursive: true });
      copyFileSync(source, path, constants.COPYFILE_EXCL);
    },
    undo() {
      if (!stored) rmSync(path, { force: true });
    },
  };
}

export class AgentSessionRuntime extends JsAgentSessionRuntime {
  constructor(session, services, factory, diagnostics = [], modelFallbackMessage) {
    super(session, services, factory, diagnostics, modelFallbackMessage, { assertSessionCwdExists, planImport });
  }
}

export async function createAgentSessionRuntime(factory, options) {
  assertSessionCwdExists(options.sessionManager, options.cwd);
  const { session, services, diagnostics, modelFallbackMessage } = await factory(options);
  return new AgentSessionRuntime(session, services, factory, diagnostics, modelFallbackMessage);
}

// Thin host adapter. Kotlin owns injection, diagnostics, cwd binding and cleanup.
export async function createAgentSessionServices(options = {}) {
  const compiled = await import("../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs");
  if (typeof compiled.jsCreateAgentSessionServices !== "function") {
    throw new Error("Compiled Kotlin jsCreateAgentSessionServices is required");
  }
  if (typeof compiled.JsSessionResourceLoader !== "function") {
    throw new Error("Compiled Kotlin JsSessionResourceLoader is required");
  }
  if (typeof compiled.jsLoadSkills !== "function" || typeof compiled.jsLoadPromptTemplates !== "function") {
    throw new Error("Compiled Kotlin resource loaders are required");
  }
  const [{ ModelRuntime }, settings, extensions, resources] = await Promise.all([
    import("./model-runtime.mjs"),
    import("./settings.mjs"),
    import("./extensions.mjs"),
    import("./resources.mjs"),
  ]);
  return compiled.jsCreateAgentSessionServices(options, {
    resolvePath,
    createModelRuntime: createOptions => ModelRuntime.create(createOptions),
    createSettingsManager: (cwd, agentDir) =>
      settings.SettingsManager.create(cwd, agentDir, { projectDirName: ".pi" }),
    createMemorySettings: initial => settings.SettingsManager.inMemory(initial ?? {}),
    loadSkills: request => resources.loadSkills({ ...request, homeDir: request.agentDir }),
    loadPromptTemplates: request => resources.loadPromptTemplates({ ...request, homeDir: request.agentDir }),
    createResourceLoader: loaderOptions => extensions.createExtensionResourceLoader(loaderOptions),
  });
}

export async function sessionModelOptions(options, manager) {
  if (options.agent) return options;
  const { modelRuntime, settingsManager: settings } = options;
  const pending = !options.model && options.resourceLoader?.getExtensions?.()?.runtime;
  const localModels = !modelRuntime && (pending?.pendingProviderRegistrations?.length ||
    pending?.pendingNativeProviderRegistrations?.length || pending?.pendingVirtualModelRegistrations?.length)
    ? new JsModelRuntime({ streamFn: options.streamFn }) : undefined;
  const runtime = modelRuntime ?? localModels;
  if (!options.model && !runtime) return options;
  if (pending && typeof jsApplyProviderRegistrations !== "function") {
    throw new Error("Compiled Kotlin jsApplyProviderRegistrations is required");
  }
  const registrationErrors = pending ? jsApplyProviderRegistrations(runtime, pending) : [];
  let { model, modelFallbackMessage } = options;
  if (!model && runtime) {
    const history = manager.buildSessionContext();
    const isContinuing = history.messages.length > 0;
    const selected = await findInitialModel({
      modelRuntime: runtime, scopedModels: [], isContinuing,
      sessionModel: isContinuing ? getBranchSelection(manager.getBranch(), (p, id) => runtime.getModel(p, id)) : undefined,
      defaultProvider: settings?.getDefaultProvider?.(), defaultModelId: settings?.getDefaultModel?.(),
    });
    model = selected.model;
    modelFallbackMessage = selected.fallbackMessage;
  }
  const thinkingLevel = jsInitializeSelection(manager, model, options.thinkingLevel,
    model && settings?.getModelThinkingLevel?.(model.provider, model.id), settings?.getDefaultThinkingLevel?.());
  return { ...options, model, thinkingLevel, modelFallbackMessage, localModels, registrationErrors,
    customStream: options.streamFn != null, streamFn: options.streamFn ?? modelRuntime?.streamSimple?.bind(modelRuntime) };
}

export async function createAgentSessionFromServices({ services, ...options }) {
  const sessionManager = options.sessionManager ?? SessionManager.inMemory(services.cwd);
  return createAgentSession({ ...options, ...services, sessionManager });
}
