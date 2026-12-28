import * as fs from "node:fs";
import { homedir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { randomUUID } from "node:crypto";
import * as sdk from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

const optional = (value) => value ?? undefined;
const fromJson = (raw) => raw == null ? undefined : JSON.parse(raw);
const json = (value) => JSON.stringify(value) ?? null;

function freeze(value) {
  if (value && typeof value === "object") {
    for (const child of Object.values(value)) freeze(child);
    Object.freeze(value);
  }
  return value;
}

export const SETTINGS_DEFAULTS = freeze(fromJson(sdk.jsSettingsDefaults()));
export const DEFAULT_TOOL_NAMES = Object.freeze(sdk.jsDefaultToolNames());
export const CACHE_WARMING_MODES = Object.freeze(sdk.jsCacheWarmingModes());
export const isToolModifier = (entry) => typeof entry === "string" && sdk.jsIsToolModifier(entry);
export const getToolListError = (entries) => optional(sdk.jsGetToolListError(entries));
export const applyToolModifiers = sdk.jsApplyToolModifiers;

export class InMemorySettingsStorage {
  #content = new Map();

  read(scope) { return this.#content.get(scope); }

  withLock(scope, transform) {
    const next = transform(this.read(scope));
    if (next !== undefined) this.#content.set(scope, next);
  }
}

function expandHome(path) {
  if (path === "~") return homedir();
  if (path.startsWith("~/") || (process.platform === "win32" && path.startsWith("~\\"))) {
    return join(homedir(), path.slice(2));
  }
  return path;
}

const pause = new Int32Array(new SharedArrayBuffer(4));

function acquireLock(lock) {
  for (let attempt = 1; ; attempt++) {
    try {
      fs.mkdirSync(lock, { mode: 0o700 });
      return;
    } catch (error) {
      if (error.code !== "EEXIST" || attempt >= 10) throw error;
      Atomics.wait(pause, 0, 0, 20);
    }
  }
}

export class FileSettingsStorage {
  #paths;

  constructor(cwd, agentDir = process.env.AUTODEV3_AGENT_DIR, projectDirName = ".autodev3") {
    if (projectDirName !== ".autodev3" && projectDirName !== ".pi") {
      throw new TypeError("Unsupported settings location");
    }
    const projectRoot = cwd ? resolve(expandHome(cwd)) : undefined;
    this.#paths = {
      global: agentDir ? join(resolve(expandHome(agentDir)), "settings.json") : undefined,
      project: projectRoot ? join(projectRoot, projectDirName, "settings.json") : undefined,
    };
  }

  path(scope) { return this.#paths[scope]; }

  #checkPath(scope, path) {
    const protectedPaths = scope === "project" ? [dirname(path), path] : [path];
    for (const entry of protectedPaths) {
      if (fs.lstatSync(entry, { throwIfNoEntry: false })?.isSymbolicLink()) {
        throw new Error(`Settings location is a symbolic link: ${entry}`);
      }
    }
  }

  read(scope) {
    const path = this.path(scope);
    if (!path) return undefined;
    try {
      this.#checkPath(scope, path);
      return fs.readFileSync(path, "utf8");
    } catch (error) {
      if (error.code !== "ENOENT") throw error;
      return undefined;
    }
  }

  withLock(scope, transform) {
    const path = this.path(scope);
    if (!path) {
      if (transform(undefined) !== undefined) throw new Error(`No ${scope} settings location configured`);
      return;
    }
    this.#checkPath(scope, path);
    fs.mkdirSync(dirname(path), { recursive: true, mode: 0o700 });
    const lock = path + ".lock";
    acquireLock(lock);
    try {
      const next = transform(this.read(scope));
      if (next === undefined) return;
      // The lock directory is exclusive and sits on the same filesystem as the destination.
      const temporary = join(lock, "settings.json");
      try {
        fs.writeFileSync(temporary, next, { encoding: "utf8", flag: "wx", mode: 0o600 });
        fs.renameSync(temporary, path);
      } finally {
        fs.rmSync(temporary, { force: true });
      }
    } finally {
      fs.rmdirSync(lock);
    }
  }
}

export class SettingsManager {
  #core;

  constructor(storage, options = {}) {
    this.#core = new sdk.JsSettingsManager(
      (scope) => {
        try {
          if (typeof storage.read === "function") return [storage.read(scope) ?? null, null];
          let current;
          storage.withLock(scope, (value) => { current = value; });
          return [current ?? null, null];
        } catch (error) {
          return [null, error?.message ?? String(error)];
        }
      },
      (scope, transform) => {
        try {
          storage.withLock(scope, (value) => optional(transform(value ?? null)));
          return null;
        } catch (error) {
          return error?.message ?? String(error);
        }
      },
      (scope) => storage.path?.(scope) ?? null,
      options.projectTrusted ?? false,
    );
  }

  static create(cwd, agentDir, options) {
    return new this(new FileSettingsStorage(cwd, agentDir, options?.projectDirName), options);
  }

  static fromStorage(storage, options) { return new this(storage, options); }

  static inMemory(settings = {}, options) {
    const storage = new InMemorySettingsStorage();
    storage.withLock("global", () => json(settings));
    return new this(storage, options);
  }

  getSettings() { return this.#core.runtimeSnapshot(); }
  getGlobalSettings() { return fromJson(this.#core.snapshot("global")); }
  getProjectSettings() { return fromJson(this.#core.snapshot("project")); }
  applyOverrides(values) { this.#core.runtimeOverrides(values); }
  isProjectTrusted() { return this.#core.isTrusted(); }
  setProjectTrusted(value) { this.#core.trust(value); }
  async reload() { this.#core.reload(); }
  async flush() {}
  drainErrors() {
    return this.#core.errors().map(([scope, path, message]) => ({
      scope, ...(path ? { path } : {}), error: new Error(message ?? "Settings operation failed"),
    }));
  }

  getCompactionSettings(model) {
    return fromJson(this.#core.compaction(model?.provider ?? null, model?.id ?? null));
  }
  getCompactionEnabled() { return this.#core.compactionEnabled(); }
  getCompactionReserveTokens(model) {
    return this.#core.compactionToken("reserveTokens", model?.provider ?? null, model?.id ?? null);
  }
  getCompactionKeepRecentTokens(model) {
    return this.#core.compactionToken("keepRecentTokens", model?.provider ?? null, model?.id ?? null);
  }
  getDefaultTools() { return fromJson(this.#core.tools()); }
  getDefaultProjectTrust() { return this.#core.projectTrust(); }
  getCacheWarmingMode() { return this.#core.warming(); }
  getOrCreateDeviceId() { return this.#core.deviceId(randomUUID); }
  getHttpIdleTimeoutMs() { return this.#core.timeout("httpIdleTimeoutMs", 300000); }
  getWebSocketConnectTimeoutMs() { return optional(this.#core.timeout("websocketConnectTimeoutMs", null)); }
  setHttpIdleTimeoutMs(value) {
    if (!Number.isFinite(value) || value < 0) throw new Error(`Invalid httpIdleTimeoutMs setting: ${value}`);
    this.setValue("httpIdleTimeoutMs", Math.floor(value));
  }
  getExternalEditorCommand() {
    const configured = this.getSettings().externalEditor;
    if (typeof configured === "string" && configured.trim()) return configured;
    return process.env.VISUAL || process.env.EDITOR || (process.platform === "win32" ? "notepad" : "nano");
  }
  getTheme() {
    const theme = this.getThemeSetting();
    return theme?.includes("/") ? undefined : theme;
  }
  getThemeSetting() {
    const theme = this.getSettings().theme;
    return typeof theme === "string" ? theme : undefined;
  }
  getSessionDir() { return settingPath(this.getSettings().sessionDir); }
  getShellPath() { return settingPath(this.getSettings().shellPath); }
  getModelThinkingLevel(provider, model) { return this.getSettings().modelThinkingLevels?.[`${provider}/${model}`]; }
  getAllModelThinkingLevels() { return this.getSettings().modelThinkingLevels ?? {}; }
  setModelThinkingLevel(provider, model, value) { this.setValue(["modelThinkingLevels", `${provider}/${model}`], value); }
  removeModelThinkingLevel(provider, model) { this.setModelThinkingLevel(provider, model, undefined); }
  getExtensionChangelogVersion(key) { return this.getSettings().extensionChangelogVersions?.[key]; }
  setExtensionChangelogVersion(key, version) { this.setValue(["extensionChangelogVersions", key], version); }
  setDefaultModelAndProvider(defaultProvider, defaultModel) { this.#core.patch("global", json({ defaultProvider, defaultModel })); }
  setNotice(key, shown) { this.setValue(["notices", key], shown); }
  getNotices() { return { ...SETTINGS_DEFAULTS.notices, ...this.getSettings().notices }; }
  getBranchSummarySettings() { return { ...SETTINGS_DEFAULTS.branchSummary, ...this.getSettings().branchSummary }; }
  getRetrySettings() {
    const { provider, ...retry } = { ...SETTINGS_DEFAULTS.retry, ...this.getSettings().retry };
    return retry;
  }
  getProviderRetrySettings() { return { ...SETTINGS_DEFAULTS.retry.provider, ...this.getSettings().retry?.provider }; }
  getTerminalCapabilityOverrides() {
    const { images, trueColor, hyperlinks } = this.getSettings().terminal ?? {};
    return {
      ...(images === false ? { images: null } : ["kitty", "iterm2"].includes(images) ? { images } : {}),
      ...(typeof trueColor === "boolean" ? { trueColor } : {}),
      ...(typeof hyperlinks === "boolean" ? { hyperlinks } : {}),
    };
  }
  setEnableAnalytics(enabled) {
    const trackingId = this.getGlobalSettings().trackingId;
    this.#core.patch("global", json(enabled && !trackingId
      ? { enableAnalytics: enabled, trackingId: randomUUID() }
      : { enableAnalytics: enabled }));
  }
  setRadiusIntroShown() { this.setValue("radiusIntroShown", true); }

  setValue(path, value, scope = "global") {
    this.#core.set(scope, Array.isArray(path) ? path : path.split("."), json(value));
  }

  editPackages(scope, edit) {
    if (typeof this.#core.editPackages !== "function") {
      throw new Error("Compiled Kotlin JsSettingsManager.editPackages is required");
    }
    return this.#core.editPackages(scope, edit);
  }
}

function settingPath(value) {
  return typeof value === "string" && value ? expandHome(value) : optional(value);
}

const clamp = (value, min, max = Infinity) => Math.max(min, Math.min(max, Math.floor(value)));
const choice = (...choices) => (value) => choices.includes(value) ? value : undefined;

// Map the public accessor names to settings keys and optional normalizers.
const accessors = {
  LastChangelogVersion: "lastChangelogVersion",
  RadiusIntroShown: ["radiusIntroShown", (v) => v === true],
  DefaultProvider: "defaultProvider",
  DefaultModel: "defaultModel",
  DefaultThinkingLevel: "defaultThinkingLevel",
  SteeringMode: ["steeringMode", choice("all", "one-at-a-time")],
  FollowUpMode: ["followUpMode", choice("all", "one-at-a-time")],
  Theme: "theme",
  Transport: "transport",
  SessionShareDestination: ["sessionShareDestination", choice("gist", "radius")],
  CompactionEnabled: "compaction.enabled",
  BranchSummarySkipPrompt: "branchSummary.skipPrompt",
  RetryEnabled: "retry.enabled",
  CacheWarmingMode: "cacheWarming",
  DefaultProjectTrust: "defaultProjectTrust",
  HideThinkingBlock: "hideThinkingBlock",
  QuietStartup: ["quietStartup", choice(true, "header")],
  ShellPath: "shellPath",
  ShellCommandPrefix: "shellCommandPrefix",
  NpmCommand: "npmCommand",
  CollapseChangelog: "collapseChangelog",
  EnableAnalytics: "enableAnalytics",
  TrackingId: "trackingId",
  EnableSkillCommands: "enableSkillCommands",
  ThinkingBudgets: "thinkingBudgets",
  ShowImages: "terminal.showImages",
  ImageWidthCells: ["terminal.imageWidthCells", (v) => Number.isFinite(v) ? clamp(v, 1) : undefined, (v) => clamp(v, 1)],
  ClearOnShrink: ["terminal.clearOnShrink", (v) => v ?? process.env.AUTODEV3_CLEAR_ON_SHRINK === "1"],
  ShowTerminalProgress: "terminal.showTerminalProgress",
  TuiMode: ["tuiMode", choice("regular")],
  FullscreenExitOutput: ["fullscreenExitOutput", choice("resume-hint")],
  FullscreenScrollbar: ["fullscreenScrollbar", choice("always", "hidden")],
  FullscreenCopyOnSelect: "fullscreenCopyOnSelect",
  FullscreenWheelScrollLines: ["fullscreenWheelScrollLines",
    (v) => Number.isFinite(v) ? clamp(v, 1, 100) : undefined,
    (v) => v === "auto" ? v : clamp(v, 1, 100)],
  ImageAutoResize: "images.autoResize",
  BlockImages: "images.blockImages",
  EnabledModels: "enabledModels",
  DoubleEscapeAction: "doubleEscapeAction",
  TreeFilterMode: ["treeFilterMode", choice("default", "no-tools", "user-only", "labeled-only", "all")],
  ShowHardwareCursor: ["showHardwareCursor", (v) => v ?? process.env.AUTODEV3_HARDWARE_CURSOR === "1"],
  EditorPaddingX: ["editorPaddingX", undefined, (v) => clamp(v, 0, 3)],
  OutputPad: ["outputPad", choice(0, 1)],
  AutocompleteMaxVisible: ["autocompleteMaxVisible", undefined, (v) => clamp(v, 3, 20)],
  CodeBlockIndent: "markdown.codeBlockIndent",
  MermaidRenderingMode: ["markdown.mermaid", choice("off", "final")],
  ShowLinkUrls: "markdown.showLinkUrls",
  Warnings: ["warnings", (v) => v ?? {}],
};

const lookup = (settings, path) => path.reduce((value, key) => value?.[key], settings);
for (const [name, descriptor] of Object.entries(accessors)) {
  const [key, read = (v) => v, write = (v) => v] = Array.isArray(descriptor) ? descriptor : [descriptor];
  const path = key.split(".");
  const getter = "get" + name;
  const setter = "set" + name;
  if (!(getter in SettingsManager.prototype)) {
    Object.defineProperty(SettingsManager.prototype, getter, {
      value() { return read(lookup(this.getSettings(), path)) ?? lookup(SETTINGS_DEFAULTS, path); },
    });
  }
  if (!(setter in SettingsManager.prototype)) {
    Object.defineProperty(SettingsManager.prototype, setter, {
      value(value) { this.setValue(path, write(value)); },
    });
  }
}

for (const [name, key] of Object.entries({
  Packages: "packages", ExtensionPaths: "extensions", SkillPaths: "skills",
  PromptTemplatePaths: "prompts", ThemePaths: "themes",
})) {
  Object.defineProperties(SettingsManager.prototype, {
    ["get" + name]: { value() {
      const value = this.getSettings()[key];
      return Array.isArray(value) ? value : [];
    } },
    ["set" + name]: { value(value) { this.setValue(key, value); } },
    ["setProject" + name]: { value(value) { this.setValue(key, value, "project"); } },
  });
}

export function collectSettingsDiagnostics(manager) {
  return manager.drainErrors().map(({ scope, path, error }) => ({
    type: "warning",
    message: path ? `Invalid settings file ${path}: ${error.message}` : `Invalid ${scope} settings: ${error.message}`,
  }));
}

export function deduplicateDiagnostics(diagnostics) {
  const seen = new Set();
  return diagnostics.filter(({ type, message }) => {
    const key = JSON.stringify([type, message]);
    if (seen.has(key)) return false;
    seen.add(key);
    return true;
  });
}
