import assert from "node:assert/strict";
import { existsSync } from "node:fs";
import { mkdir, mkdtemp, rm, symlink, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
  JsDefaultResourceLoader, jsLoadProjectContextFiles,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { DefaultResourceLoader, loadProjectContextFiles } from "../coding-agent/js/trusted-resources.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";
import { clearExtensionCache } from "../coding-agent/js/trusted-extensions.mjs";

if (typeof JsDefaultResourceLoader !== "function" || typeof jsLoadProjectContextFiles !== "function") {
  throw new Error("Compiled Kotlin resource loader is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const DIRECTORY_LINK = process.platform === "win32" ? "junction" : "dir";

async function fixture(t, prefix = "sdk-trusted-resources-") {
  await mkdir(workspace, { recursive: true });
  const root = await mkdtemp(join(workspace, prefix));
  t.after(() => rm(root, { recursive: true, force: true }));
  const cwd = join(root, "project");
  const agentDir = join(root, "agent");
  await mkdir(cwd, { recursive: true });
  await mkdir(agentDir, { recursive: true });
  await writeFile(join(cwd, "package.json"), JSON.stringify({ type: "module" }));
  return { root, cwd, agentDir };
}

async function open(t, options) {
  const loader = new DefaultResourceLoader(options);
  t.after(() => loader.dispose());
  return loader;
}

function commandExt(name) {
  return `export default pi => pi.registerCommand(${JSON.stringify(name)}, { handler: async () => {} });\n`;
}

function toolExt(name) {
  return `export default pi => pi.registerTool({
    name: ${JSON.stringify(name)}, label: ${JSON.stringify(name)}, description: ${JSON.stringify(name)},
    parameters: { type: "object", properties: {} },
    execute: async () => ({ content: [] }),
  });\n`;
}

async function writeSkill(dir, name, description) {
  const skillDir = join(dir, name);
  await mkdir(skillDir, { recursive: true });
  const filePath = join(skillDir, "SKILL.md");
  await writeFile(filePath, `---\nname: ${name}\ndescription: ${description}\n---\n${name} body\n`);
  return filePath;
}

function themeJson(name) {
  return JSON.stringify({
    name,
    colors: { muted: "#111111", text: "#eeeeee", selectedBg: "#222222", thinkingXhigh: "#333333" },
  });
}

function names(loader, kind) {
  if (kind === "skills") return loader.getSkills().skills.map(item => item.name);
  if (kind === "prompts") return loader.getPrompts().prompts.map(item => item.name);
  return loader.getThemes().themes.map(item => item.name);
}

function fixtureAgents(loader, root) {
  return loader.getAgentsFiles().agentsFiles.filter(item => item.path.startsWith(root));
}

test("compiled Kotlin loader starts empty and requires explicit directories", async t => {
  const { cwd, agentDir } = await fixture(t);
  assert.throws(() => new DefaultResourceLoader({ agentDir }), /cwd and agentDir/);
  assert.throws(() => new DefaultResourceLoader({ cwd }), /cwd and agentDir/);
  const loader = await open(t, { cwd, agentDir, projectTrusted: true });
  assert.deepEqual(loader.getExtensions().extensions, []);
  assert.deepEqual(loader.getSkills().skills, []);
  assert.deepEqual(loader.getPrompts().prompts, []);
  assert.deepEqual(loader.getThemes().themes, []);
  await writeSkill(join(agentDir, "skills"), "inbox", "inbox");
  await loader.reload();
  assert.deepEqual(names(loader, "skills"), ["inbox"]);
});

test("local packages keep package metadata for skills, prompts and themes", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const pkg = join(root, "local-pkg");
  await mkdir(join(pkg, "skills", "pkg-skill"), { recursive: true });
  await mkdir(join(pkg, "prompts"), { recursive: true });
  await mkdir(join(pkg, "themes"), { recursive: true });
  await writeFile(join(pkg, "package.json"), JSON.stringify({
    name: "local-pkg", version: "1.0.0",
    pi: { skills: ["./skills/pkg-skill"], prompts: ["./prompts/pkg.md"], themes: ["./themes/pkg.json"] },
  }));
  await writeSkill(join(pkg, "skills"), "pkg-skill", "pkg");
  await writeFile(join(pkg, "prompts", "pkg.md"), "Package prompt\n");
  await writeFile(join(pkg, "themes", "pkg.json"), themeJson("pkg-theme"));
  const settingsManager = SettingsManager.inMemory({ packages: [pkg] }, { projectTrusted: true });
  const loader = await open(t, { cwd, agentDir, settingsManager, projectTrusted: true, noExtensions: true });
  await loader.reload();
  const expected = { source: pkg, scope: "user", origin: "package", baseDir: pkg };
  assert.equal(loader.getSkills().skills.find(item => item.name === "pkg-skill")?.sourceInfo.source, expected.source);
  assert.equal(loader.getSkills().skills.find(item => item.name === "pkg-skill")?.sourceInfo.origin, "package");
  assert.equal(loader.getPrompts().prompts.find(item => item.name === "pkg")?.sourceInfo.scope, "user");
  assert.equal(loader.getThemes().themes.find(item => item.name === "pkg-theme")?.sourceInfo.baseDir, pkg);
  assert.match(JSON.stringify(loader.getThemes().themes.find(item => item.name === "pkg-theme")?.sourceInfo), /"origin":"package"/);

  const broken = join(root, "invalid-pkg");
  await mkdir(join(broken, "extensions"), { recursive: true });
  await writeFile(join(broken, "package.json"), "{");
  await writeFile(join(broken, "extensions", "broken.js"), "export default function() {}\n");
  const invalid = await open(t, {
    cwd, agentDir, projectTrusted: true,
    settingsManager: SettingsManager.inMemory({ packages: [broken] }, { projectTrusted: true }),
  });
  await assert.rejects(invalid.reload(), SyntaxError);
});

test("trusted project resources win collisions and keep command duplicates", async t => {
  const { cwd, agentDir } = await fixture(t);
  const userPrompt = join(agentDir, "prompts", "commit.md");
  const projectPrompt = join(cwd, ".pi", "prompts", "commit.md");
  await mkdir(join(agentDir, "prompts"), { recursive: true });
  await mkdir(join(cwd, ".pi", "prompts"), { recursive: true });
  await writeFile(userPrompt, "User prompt");
  await writeFile(projectPrompt, "Project prompt");
  const userSkill = await writeSkill(join(agentDir, "skills"), "collision-skill", "user");
  const projectSkill = await writeSkill(join(cwd, ".pi", "skills"), "collision-skill", "project");
  await mkdir(join(agentDir, "themes"), { recursive: true });
  await mkdir(join(cwd, ".pi", "themes"), { recursive: true });
  await writeFile(join(agentDir, "themes", "collision.json"), themeJson("collision-theme"));
  await writeFile(join(cwd, ".pi", "themes", "collision.json"), themeJson("collision-theme"));
  await mkdir(join(agentDir, "extensions"), { recursive: true });
  await mkdir(join(cwd, ".pi", "extensions"), { recursive: true });
  await writeFile(join(agentDir, "extensions", "user.js"), commandExt("deploy"));
  await writeFile(join(cwd, ".pi", "extensions", "project.js"), commandExt("deploy"));
  const loader = await open(t, { cwd, agentDir, projectTrusted: true });
  await loader.reload();
  assert.equal(loader.getPrompts().prompts.find(item => item.name === "commit")?.filePath, projectPrompt);
  assert.equal(loader.getSkills().skills.find(item => item.name === "collision-skill")?.filePath, projectSkill);
  assert.equal(loader.getThemes().themes.find(item => item.name === "collision-theme")?.sourcePath,
    join(cwd, ".pi", "themes", "collision.json"));
  assert.equal(loader.getSkills().diagnostics.some(item =>
    item.type === "collision" && item.collision?.loserPath === userSkill), true);
  assert.equal(loader.getPrompts().diagnostics.some(item =>
    item.type === "collision" && item.message === 'name "/commit" collision' && item.collision?.loserPath === userPrompt), true);
  assert.equal(loader.getExtensions().extensions.length, 2);
  assert.equal(loader.getExtensions().errors.some(item => String(item.error).includes("conflicts")), false);
  assert.equal(loader.getExtensions().extensions.every(item => item.commands.has("deploy")), true);
});

test("tool conflicts are reported while both extensions stay loaded", async t => {
  const { cwd, agentDir } = await fixture(t);
  await mkdir(join(agentDir, "extensions", "ext1"), { recursive: true });
  await mkdir(join(agentDir, "extensions", "ext2"), { recursive: true });
  await writeFile(join(agentDir, "extensions", "ext1", "index.js"), toolExt("duplicate-tool"));
  await writeFile(join(agentDir, "extensions", "ext2", "index.js"), toolExt("duplicate-tool"));
  const loader = await open(t, {
    cwd, agentDir, projectTrusted: true, noSkills: true, noPromptTemplates: true, noThemes: true, noContextFiles: true,
  });
  await loader.reload();
  assert.equal(loader.getExtensions().extensions.length, 2);
  assert.equal(loader.getExtensions().errors.some(item =>
    item.error.includes("duplicate-tool") && item.error.includes("conflicts")), true);
});

test("manual reload picks up files, removals and settings filters", async t => {
  const { cwd, agentDir } = await fixture(t);
  await mkdir(join(agentDir, "extensions"), { recursive: true });
  await mkdir(join(agentDir, "prompts"), { recursive: true });
  await writeFile(join(agentDir, "extensions", "keep.js"), commandExt("keep"));
  await writeFile(join(agentDir, "prompts", "review.md"), "Review the change\n");
  const loader = await open(t, { cwd, agentDir, projectTrusted: true, noSkills: true, noThemes: true });
  await loader.reload();
  assert.equal(loader.getExtensions().extensions[0].commands.has("keep"), true);
  assert.deepEqual(names(loader, "prompts"), ["review"]);
  await writeFile(join(agentDir, "extensions", "added.js"), commandExt("added"));
  await rm(join(agentDir, "extensions", "keep.js"));
  await writeFile(join(agentDir, "prompts", "notes.md"), "Collect notes\n");
  await loader.reload();
  assert.deepEqual(loader.getExtensions().extensions.map(item => [...item.commands.keys()][0]).sort(), ["added"]);
  assert.deepEqual(names(loader, "prompts").sort(), ["notes", "review"]);
  await writeFile(join(agentDir, "settings.json"), JSON.stringify({ prompts: ["-prompts/review.md"] }));
  await loader.reload();
  assert.deepEqual(names(loader, "prompts"), ["notes"]);
});

test("reload clears the factory cache and trust bootstrap reuses user modules", async t => {
  const { cwd, agentDir } = await fixture(t);
  clearExtensionCache();
  t.after(() => clearExtensionCache());
  const key = "__sdkTrustedResourceCache";
  globalThis[key] = { moduleLoads: 0, factoryRuns: 0 };
  t.after(() => { delete globalThis[key]; });
  await mkdir(join(agentDir, "extensions"), { recursive: true });
  await mkdir(join(cwd, ".pi", "extensions"), { recursive: true });
  await writeFile(join(agentDir, "extensions", "counting.js"), `
    const state = (globalThis.${key} ??= {});
    state.moduleLoads = (state.moduleLoads ?? 0) + 1;
    export default function () { state.factoryRuns = (state.factoryRuns ?? 0) + 1; }
  `);
  const loader = await open(t, {
    cwd, agentDir, projectTrusted: true, noSkills: true, noPromptTemplates: true, noThemes: true, noContextFiles: true,
  });
  await loader.reload();
  await loader.reload();
  assert.deepEqual(globalThis[key], { moduleLoads: 2, factoryRuns: 2 });

  const trustKey = "__sdkTrustedResourceTrust";
  globalThis[trustKey] = 0;
  t.after(() => { delete globalThis[trustKey]; });
  await writeFile(join(agentDir, "extensions", "user-trust.js"), `
    globalThis.${trustKey} = (globalThis.${trustKey} ?? 0) + 1;
    export default pi => pi.registerCommand("user-trust", { handler: async () => {} });
  `);
  await writeFile(join(cwd, ".pi", "extensions", "project.js"), commandExt("project-trusted"));
  const trusting = await open(t, {
    cwd, agentDir, noSkills: true, noPromptTemplates: true, noThemes: true, noContextFiles: true,
  });
  let preview;
  await trusting.reload({
    resolveProjectTrust: async ({ extensionsResult }) => {
      preview = extensionsResult.extensions.map(item => item.path);
      return true;
    },
  });
  assert.equal(preview.includes(join(cwd, ".pi", "extensions", "project.js")), false);
  assert.equal(preview.includes(join(agentDir, "extensions", "user-trust.js")), true);
  assert.equal(trusting.getExtensions().extensions.some(item => item.path.endsWith("project.js")), true);
  assert.equal(globalThis[trustKey], 1);
});

test("untrusted cwd skips project .pi resources and project SYSTEM", async t => {
  const { cwd, agentDir } = await fixture(t);
  await mkdir(join(cwd, ".pi", "extensions"), { recursive: true });
  await mkdir(join(cwd, ".pi", "prompts"), { recursive: true });
  await mkdir(join(cwd, ".pi", "themes"), { recursive: true });
  await writeFile(join(cwd, ".pi", "SYSTEM.md"), "Project system prompt.");
  await writeFile(join(cwd, ".pi", "APPEND_SYSTEM.md"), "Project append.");
  await writeFile(join(agentDir, "SYSTEM.md"), "Global system prompt.");
  await writeFile(join(agentDir, "APPEND_SYSTEM.md"), "Global append.");
  await writeFile(join(cwd, ".pi", "extensions", "project.js"), `throw new Error("should not load");\n`);
  await writeSkill(join(cwd, ".pi", "skills"), "project-skill", "project");
  await writeSkill(join(agentDir, "skills"), "user-skill", "user");
  await mkdir(join(agentDir, "prompts"), { recursive: true });
  await writeFile(join(cwd, ".pi", "prompts", "project.md"), "Project prompt");
  await writeFile(join(agentDir, "prompts", "user.md"), "User prompt");
  await writeFile(join(cwd, ".pi", "themes", "project.json"), themeJson("project-theme"));
  const pkg = join(cwd, "secret-pkg");
  await mkdir(join(pkg, "skills", "secret"), { recursive: true });
  await writeFile(join(pkg, "package.json"), JSON.stringify({ name: "secret-pkg" }));
  await writeSkill(join(pkg, "skills"), "secret", "secret");
  await writeFile(join(cwd, ".pi", "settings.json"), JSON.stringify({ packages: [pkg] }));
  const loader = await open(t, { cwd, agentDir });
  await loader.reload();
  assert.equal(loader.getSystemPrompt(), "Global system prompt.");
  assert.deepEqual(loader.getAppendSystemPrompt(), ["Global append."]);
  assert.deepEqual(loader.getExtensions().extensions, []);
  assert.deepEqual(loader.getExtensions().errors, []);
  assert.deepEqual(names(loader, "skills"), ["user-skill"]);
  assert.deepEqual(names(loader, "prompts"), ["user"]);
  assert.equal(names(loader, "themes").includes("project-theme"), false);
});

test("untrusted AGENTS stay closed unless readProjectContext is true", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  await mkdir(join(cwd, ".pi"), { recursive: true });
  await writeFile(join(agentDir, "AGENTS.md"), "Global instructions");
  await writeFile(join(cwd, "AGENTS.md"), "Project instructions");
  await writeFile(join(cwd, ".pi", "SYSTEM.md"), "Project system prompt.");
  await writeFile(join(agentDir, "SYSTEM.md"), "Global system prompt.");
  await writeSkill(join(cwd, ".pi", "skills"), "project-skill", "project");

  const closed = await open(t, { cwd, agentDir, noThemes: true, noPromptTemplates: true, noExtensions: true });
  await closed.reload();
  assert.equal(fixtureAgents(closed, root).some(item => item.path === join(agentDir, "AGENTS.md")), true);
  assert.equal(
    fixtureAgents(closed, root).some(item => item.path === join(cwd, "AGENTS.md")),
    false,
    "untrusted loaders must not read project AGENTS.md unless readProjectContext is true",
  );
  assert.equal(closed.getSystemPrompt(), "Global system prompt.");
  assert.equal(names(closed, "skills").includes("project-skill"), false);

  const opened = await open(t, {
    cwd, agentDir, readProjectContext: true, noThemes: true, noPromptTemplates: true, noExtensions: true,
  });
  await opened.reload();
  assert.equal(fixtureAgents(opened, root).some(item => item.path === join(cwd, "AGENTS.md")), true);
  assert.equal(opened.getSystemPrompt(), "Global system prompt.");
  assert.equal(names(opened, "skills").includes("project-skill"), false);

  const trusted = await open(t, {
    cwd, agentDir, projectTrusted: true, noThemes: true, noPromptTemplates: true, noExtensions: true,
  });
  await trusted.reload();
  assert.equal(fixtureAgents(trusted, root).some(item => item.path === join(cwd, "AGENTS.md")), true);
  assert.equal(trusted.getSystemPrompt(), "Project system prompt.");
});

test("remote package sources warn without installing or touching the network", async t => {
  const { cwd, agentDir } = await fixture(t);
  const hits = [];
  const originalFetch = globalThis.fetch;
  globalThis.fetch = (...args) => {
    hits.push(args);
    throw new Error("network blocked");
  };
  t.after(() => { globalThis.fetch = originalFetch; });
  const settingsManager = SettingsManager.inMemory({
    packages: ["npm:broken-package", "git:https://example.invalid/repo.git", "https://example.invalid/pkg.tgz"],
  }, { projectTrusted: true });
  const loader = await open(t, { cwd, agentDir, settingsManager, projectTrusted: true });
  await loader.reload();
  const warnings = loader.getExtensions().warnings ?? [];
  assert.deepEqual(warnings.map(item => item.path), [
    "npm:broken-package", "git:https://example.invalid/repo.git", "https://example.invalid/pkg.tgz",
  ]);
  assert.equal(warnings.every(item => /unsupported remote package source/.test(item.warning)), true);
  assert.equal(warnings[0].warning.includes('Run "pi remove npm:broken-package"'), true);
  assert.deepEqual(hits, []);
  assert.equal(existsSync(join(agentDir, "npm")), false);
  assert.equal(existsSync(join(cwd, ".pi", "npm")), false);

  const temporary = await open(t, {
    cwd, agentDir, projectTrusted: true, additionalExtensionPaths: ["npm:broken-package"],
    settingsManager: SettingsManager.inMemory({}, { projectTrusted: true }),
  });
  await temporary.reload();
  const cliWarnings = temporary.getExtensions().warnings ?? [];
  assert.equal(cliWarnings.length, 1);
  assert.equal(cliWarnings[0].warning.includes("Check the source and try again."), true);
  assert.equal(cliWarnings[0].warning.includes("pi remove"), false);
  assert.deepEqual(hits, []);
});

test("package host-dependency warnings ignore the project manifest", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  await mkdir(join(cwd, ".pi", "extensions"), { recursive: true });
  await writeFile(join(cwd, "package.json"), JSON.stringify({
    type: "module", dependencies: { "@earendil-works/pi-coding-agent": "1.0.0" },
  }));
  await writeFile(join(cwd, ".pi", "extensions", "project-extension.js"), "export default function() {}\n");
  const projectLoader = await open(t, {
    cwd, agentDir, projectTrusted: true, noSkills: true, noPromptTemplates: true, noThemes: true,
  });
  await projectLoader.reload();
  assert.equal(projectLoader.getExtensions().extensions.length, 1);
  assert.deepEqual(projectLoader.getExtensions().warnings, []);

  const pkg = join(root, "extension-package");
  await mkdir(join(pkg, "extensions"), { recursive: true });
  await writeFile(join(pkg, "package.json"), JSON.stringify({
    name: "extension-package", type: "module",
    dependencies: { "@earendil-works/pi-coding-agent": "1.0.0" },
  }));
  await writeFile(join(pkg, "extensions", "package-extension.js"), "export default function() {}\n");
  const packaged = await open(t, {
    cwd, agentDir, projectTrusted: true, noSkills: true, noPromptTemplates: true, noThemes: true,
    settingsManager: SettingsManager.inMemory({ packages: [pkg] }, { projectTrusted: true }),
  });
  await packaged.reload();
  assert.equal(packaged.getExtensions().extensions.some(item => item.path.endsWith("package-extension.js")), true);
  assert.deepEqual(packaged.getExtensions().warnings, [{
    path: join(pkg, "package.json"),
    warning: 'Host-provided extension packages must be declared in peerDependencies with a "*" range, not dependencies: @earendil-works/pi-coding-agent. Installed copies can bypass the extension loader and create duplicate runtime modules.',
  }]);
});

test("context files honor override, ancestor layering and symlink dedup", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const nested = join(cwd, "service");
  await mkdir(nested, { recursive: true });
  await writeFile(join(agentDir, "AGENTS.md"), "global instructions");
  await writeFile(join(agentDir, "AGENTS.override.md"), "global override");
  await writeFile(join(cwd, "AGENTS.md"), "project instructions");
  await writeFile(join(nested, "AGENTS.md"), "service instructions");
  await writeFile(join(nested, "AGENTS.override.md"), "service override");
  const loader = await open(t, {
    cwd: nested, agentDir, projectTrusted: true, noSkills: true, noPromptTemplates: true, noThemes: true, noExtensions: true,
  });
  await loader.reload();
  assert.deepEqual(fixtureAgents(loader, root), [
    { path: join(agentDir, "AGENTS.override.md"), content: "global override" },
    { path: join(cwd, "AGENTS.md"), content: "project instructions" },
    { path: join(nested, "AGENTS.override.md"), content: "service override" },
  ]);

  const skipped = await open(t, {
    cwd, agentDir, projectTrusted: true, noContextFiles: true,
    noSkills: true, noPromptTemplates: true, noThemes: true, noExtensions: true,
  });
  await skipped.reload();
  assert.deepEqual(skipped.getAgentsFiles().agentsFiles, []);

  const shared = join(root, "shared");
  const projectDir = join(shared, "project");
  const linkedAgent = join(root, "linked-agent");
  await mkdir(projectDir, { recursive: true });
  await writeFile(join(shared, "AGENTS.md"), "shared instructions");
  await symlink(shared, linkedAgent, DIRECTORY_LINK);
  assert.deepEqual(
    loadProjectContextFiles({ cwd: projectDir, agentDir: linkedAgent })
      .filter(item => item.path.startsWith(root))
      .map(item => item.path),
    [join(linkedAgent, "AGENTS.md")],
  );
});

test("trust preview keeps the active generation and never runs project extensions", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const lifeKey = "__sdkTrustPreviewLife";
  const projectKey = "__sdkTrustPreviewProject";
  globalThis[lifeKey] = { loads: 0, disposed: [] };
  globalThis[projectKey] = 0;
  t.after(() => { delete globalThis[lifeKey]; delete globalThis[projectKey]; });

  await mkdir(join(agentDir, "extensions"), { recursive: true });
  await mkdir(join(agentDir, "prompts"), { recursive: true });
  await mkdir(join(cwd, ".pi", "extensions"), { recursive: true });
  await mkdir(join(cwd, ".pi", "prompts"), { recursive: true });
  await writeFile(join(agentDir, "AGENTS.md"), "Global instructions");
  await writeFile(join(cwd, "AGENTS.md"), "Project instructions");
  await writeFile(join(agentDir, "SYSTEM.md"), "Global system prompt.");
  await writeFile(join(cwd, ".pi", "SYSTEM.md"), "Project system prompt.");
  await writeFile(join(agentDir, "prompts", "user.md"), "User prompt");
  await writeFile(join(cwd, ".pi", "prompts", "project.md"), "Project prompt");
  await writeSkill(join(agentDir, "skills"), "user-skill", "user");
  await writeSkill(join(cwd, ".pi", "skills"), "project-skill", "project");
  await writeFile(join(agentDir, "extensions", "user.js"), `
    const state = (globalThis.${lifeKey} ??= { loads: 0, disposed: [] });
    export default pi => {
      const generation = ++state.loads;
      pi.registerCommand("user-preview", { handler: async () => {} });
      pi.onDispose(() => state.disposed.push(generation));
    };
  `);
  await writeFile(join(cwd, ".pi", "extensions", "project.js"), `
    globalThis.${projectKey} = (globalThis.${projectKey} ?? 0) + 1;
    export default pi => pi.registerCommand("project-preview", { handler: async () => {} });
  `);

  const settingsManager = SettingsManager.inMemory({}, { projectTrusted: true });
  let previewBoom = false;
  const reloadSettings = settingsManager.reload.bind(settingsManager);
  settingsManager.reload = async () => {
    if (previewBoom) throw new Error("preview boom");
    return reloadSettings();
  };
  const loader = await open(t, {
    cwd, agentDir, settingsManager, projectTrusted: true, noThemes: true,
  });
  await loader.reload();
  assert.equal(settingsManager.isProjectTrusted(), true);
  assert.deepEqual(names(loader, "skills").sort(), ["project-skill", "user-skill"]);
  assert.deepEqual(names(loader, "prompts").sort(), ["project", "user"]);
  assert.equal(loader.getSystemPrompt(), "Project system prompt.");
  assert.equal(fixtureAgents(loader, root).some(item => item.path === join(cwd, "AGENTS.md")), true);
  assert.equal(loader.getExtensions().extensions.some(item => item.path.endsWith("project.js")), true);
  assert.equal(globalThis[projectKey], 1);
  const extraSkill = await writeSkill(join(root, "extra-skills"), "extended-skill", "extended");
  loader.extendResources({
    skillPaths: [{ path: extraSkill, metadata: { source: "cli", scope: "temporary", origin: "top-level" } }],
  });
  assert.equal(names(loader, "skills").includes("extended-skill"), true);

  const preview = await loader.loadProjectTrustExtensions();
  assert.equal(preview.extensions.some(item => item.path.endsWith("project.js")), false);
  assert.equal(preview.extensions.some(item => item.path.endsWith("user.js")), true);
  assert.equal(globalThis[projectKey], 1, "preview must not execute unauthorized project extensions");
  assert.equal(settingsManager.isProjectTrusted(), false);
  assert.deepEqual(names(loader, "skills").sort(), ["extended-skill", "project-skill", "user-skill"]);
  assert.deepEqual(names(loader, "prompts").sort(), ["project", "user"]);
  assert.equal(loader.getSystemPrompt(), "Project system prompt.");
  assert.equal(fixtureAgents(loader, root).some(item => item.path === join(cwd, "AGENTS.md")), true);
  assert.equal(loader.getExtensions().extensions.some(item => item.path.endsWith("project.js")), true);
  loader.extendResources({
    skillPaths: [{ path: extraSkill, metadata: { source: "cli", scope: "temporary", origin: "top-level" } }],
  });
  assert.deepEqual(globalThis[lifeKey].disposed, []);

  const previewAgain = await loader.loadProjectTrustExtensions();
  assert.equal(previewAgain.extensions.some(item => item.path.endsWith("project.js")), false);
  assert.equal(globalThis[projectKey], 1);
  assert.deepEqual(names(loader, "skills").sort(), ["extended-skill", "project-skill", "user-skill"]);
  assert.equal(globalThis[lifeKey].disposed.includes(2), true);
  assert.equal(globalThis[lifeKey].disposed.includes(1), false);

  previewBoom = true;
  await assert.rejects(loader.loadProjectTrustExtensions(), /preview boom/);
  previewBoom = false;
  assert.deepEqual(names(loader, "skills").sort(), ["extended-skill", "project-skill", "user-skill"]);
  assert.equal(loader.getSystemPrompt(), "Project system prompt.");
  loader.extendResources({
    skillPaths: [{ path: extraSkill, metadata: { source: "cli", scope: "temporary", origin: "top-level" } }],
  });
  assert.equal(globalThis[lifeKey].disposed.includes(1), false);

  let decided;
  await loader.reload({
    resolveProjectTrust: async ({ extensionsResult }) => {
      decided = extensionsResult.extensions.map(item => item.path);
      return true;
    },
  });
  assert.equal(decided.some(path => path.endsWith("project.js")), false);
  assert.equal(decided.some(path => path.endsWith("user.js")), true);
  assert.equal(settingsManager.isProjectTrusted(), true);
  assert.equal(loader.getExtensions().extensions.some(item => item.path.endsWith("project.js")), true);
  assert.equal(globalThis[projectKey], 2);
  assert.equal(loader.getSystemPrompt(), "Project system prompt.");
  assert.equal(names(loader, "skills").includes("project-skill"), true);

  await loader.reload({ resolveProjectTrust: async () => false });
  assert.equal(settingsManager.isProjectTrusted(), false);
  assert.equal(loader.getExtensions().extensions.some(item => item.path.endsWith("project.js")), false);
  assert.equal(names(loader, "skills").includes("project-skill"), false);
  assert.equal(loader.getSystemPrompt(), "Global system prompt.");
  assert.equal(globalThis[projectKey], 2);

  await loader.dispose();
  assert.equal(globalThis[lifeKey].disposed.includes(1), true);
});
