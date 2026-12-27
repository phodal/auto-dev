import { constants, copyFileSync, existsSync, mkdirSync, rmSync } from "node:fs";
import { basename, parse, resolve } from "node:path";
import { JsAgentSessionRuntime, jsInitializeSelection } from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createAgentSession, SessionManager } from "./index.mjs";
import { findInitialModel } from "./model-resolver.mjs";
import { pathsEqual, resolvePath } from "./paths.mjs";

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

// The default Node host uses explicit capabilities only. The caller owns provider and loader creation.
export async function createAgentSessionServices({ cwd, agentDir, modelRuntime, settingsManager, resourceLoader }) {
  return { cwd: resolvePath(cwd), agentDir: agentDir && resolvePath(agentDir), modelRuntime, settingsManager,
    resourceLoader, diagnostics: [] };
}

export async function sessionModelOptions(options, manager) {
  const { modelRuntime: runtime, settingsManager: settings } = options;
  if (options.agent || (!options.model && !runtime)) return options;
  let { model, modelFallbackMessage } = options;
  if (!model && runtime) {
    const history = manager.buildSessionContext();
    const isContinuing = history.messages.length > 0;
    const selected = await findInitialModel({
      modelRuntime: runtime, scopedModels: [], isContinuing,
      sessionModel: isContinuing ? history.model : undefined,
      defaultProvider: settings?.getDefaultProvider?.(), defaultModelId: settings?.getDefaultModel?.(),
    });
    model = selected.model;
    modelFallbackMessage = selected.fallbackMessage;
  }
  const thinkingLevel = jsInitializeSelection(manager, model, options.thinkingLevel,
    model && settings?.getModelThinkingLevel?.(model.provider, model.id), settings?.getDefaultThinkingLevel?.());
  return { ...options, model, thinkingLevel, modelFallbackMessage,
    streamFn: options.streamFn ?? runtime?.streamSimple?.bind(runtime) };
}

export async function createAgentSessionFromServices({ services, ...options }) {
  const sessionManager = options.sessionManager ?? SessionManager.inMemory(services.cwd);
  const config = await sessionModelOptions({ ...options, ...services, sessionManager }, sessionManager);
  return { ...await createAgentSession(config), modelFallbackMessage: config.modelFallbackMessage };
}
