import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { JsSessionResourceLoader } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { createExtensionResourceLoader } from "../coding-agent/js/extensions.mjs";
import { resolvePath } from "../coding-agent/js/paths.mjs";
import { loadPromptTemplates, loadSkills } from "../coding-agent/js/resources.mjs";
import { createAgentSessionServices } from "../coding-agent/js/runtime.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";

if (typeof JsSessionResourceLoader !== "function") {
  throw new Error("Compiled Kotlin JsSessionResourceLoader is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const root = await mkdtemp(join(workspace, "sdk-skill-priority-"));
  t.after(() => rm(root, { recursive: true, force: true }));
  const cwd = join(root, "project");
  const agentDir = join(root, "agent");
  await mkdir(cwd, { recursive: true });
  await mkdir(agentDir, { recursive: true });
  return { root, cwd, agentDir };
}

async function writeSkill(dir, name, description, body = `${name} body`) {
  const skillDir = join(dir, name);
  await mkdir(skillDir, { recursive: true });
  const filePath = join(skillDir, "SKILL.md");
  await writeFile(filePath, `---\nname: ${name}\ndescription: ${description}\n---\n${body}\n`);
  return filePath;
}

async function writePrompt(dir, name, body) {
  await mkdir(dir, { recursive: true });
  const filePath = join(dir, `${name}.md`);
  await writeFile(filePath, body);
  return filePath;
}

function names(loader, kind) {
  return (kind === "skills" ? loader.getSkills().skills : loader.getPrompts().prompts).map(item => item.name);
}

function host(seen = []) {
  return {
    resolvePath: (value, base) => resolvePath(value, base ?? "."),
    loadSkills: request => {
      seen.push({ kind: "skills", includeDefaults: request.includeDefaults, paths: [...(request.skillPaths ?? [])] });
      return loadSkills({ ...request, homeDir: request.agentDir });
    },
    loadPromptTemplates: request => {
      seen.push({ kind: "prompts", includeDefaults: request.includeDefaults, paths: [...(request.promptPaths ?? [])] });
      return loadPromptTemplates({ ...request, homeDir: request.agentDir });
    },
  };
}

async function openLoader(options) {
  const loader = new JsSessionResourceLoader(options, options.host ?? host());
  await loader.reload();
  return loader;
}

async function openServices(t, options) {
  const services = await createAgentSessionServices(options);
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  return services;
}

function trustedSettings(cwd, agentDir, extras = {}) {
  return SettingsManager.create(cwd, agentDir, { projectTrusted: true, projectDirName: ".pi", ...extras });
}

test("agentDir skills and prompts load, extra markdown is ignored, invalid prompt siblings stay", async t => {
  const { cwd, agentDir } = await fixture(t);
  await mkdir(join(agentDir, "skills"), { recursive: true });
  await writeFile(join(agentDir, "skills", "test-skill.md"),
    "---\nname: test-skill\ndescription: A test skill\n---\nSkill content here.\n");
  const nested = join(agentDir, "skills", "pi-skills", "browser-tools");
  await mkdir(nested, { recursive: true });
  await writeFile(join(nested, "SKILL.md"), "---\nname: browser-tools\ndescription: Browser tools\n---\nSkill content here.\n");
  await writeFile(join(nested, "EFFICIENCY.md"), "No frontmatter here");
  const promptsDir = join(agentDir, "prompts");
  await writePrompt(promptsDir, "test-prompt", "---\ndescription: A test prompt\n---\nPrompt content.\n");
  const invalidPromptPath = await writePrompt(promptsDir, "invalid", "---\ndescription: Broken: unquoted colon\n---\nDo something.\n");
  await writePrompt(promptsDir, "valid", "Valid prompt content.");

  const services = await openServices(t, { cwd, agentDir });
  const skills = services.resourceLoader.getSkills();
  const prompts = services.resourceLoader.getPrompts();
  assert.equal(skills.skills.some(skill => skill.name === "test-skill"), true);
  assert.equal(skills.skills.some(skill => skill.name === "browser-tools"), true);
  assert.equal(skills.diagnostics.some(item => item.path?.endsWith("EFFICIENCY.md")), false);
  assert.equal(prompts.prompts.some(prompt => prompt.name === "test-prompt"), true);
  assert.deepEqual(prompts.prompts.filter(prompt => prompt.name === "valid" || prompt.name === "invalid").map(prompt => prompt.name), ["valid"]);
  assert.equal(prompts.diagnostics.some(item => item.path === invalidPromptPath && item.type === "warning"
    && String(item.message).includes("line 1, column 14")), true);
});

test("trusted project skills and prompts win same-name collisions", async t => {
  const { cwd, agentDir } = await fixture(t);
  const userPrompt = await writePrompt(join(agentDir, "prompts"), "commit", "User prompt");
  const projectPrompt = await writePrompt(join(cwd, ".pi", "prompts"), "commit", "Project prompt");
  const userSkill = await writeSkill(join(agentDir, "skills"), "collision-skill", "user", "User skill");
  const projectSkill = await writeSkill(join(cwd, ".pi", "skills"), "collision-skill", "project", "Project skill");
  const settingsManager = trustedSettings(cwd, agentDir);
  const services = await openServices(t, { cwd, agentDir, settingsManager });
  const skill = services.resourceLoader.getSkills().skills.find(item => item.name === "collision-skill");
  const prompt = services.resourceLoader.getPrompts().prompts.find(item => item.name === "commit");
  assert.equal(skill?.filePath, projectSkill);
  assert.equal(prompt?.filePath, projectPrompt);
  assert.equal(services.resourceLoader.getSkills().diagnostics.some(item =>
    item.type === "collision" && item.collision?.loserPath === userSkill), true);
  assert.equal(services.resourceLoader.getPrompts().diagnostics.some(item =>
    item.type === "collision" && item.message === 'name "/commit" collision' && item.collision?.loserPath === userPrompt), true);
});

test("settings +/- overrides apply before skill and prompt collisions", async t => {
  const { cwd, agentDir } = await fixture(t);
  await writeSkill(join(agentDir, "skills"), "collision-skill", "user");
  const projectSkill = await writeSkill(join(cwd, ".pi", "skills"), "collision-skill", "project");
  await writeSkill(join(agentDir, "skills"), "skip-skill", "Skip me");
  await writePrompt(join(agentDir, "prompts"), "skip", "Skip prompt");
  await writePrompt(join(agentDir, "prompts"), "commit", "User prompt");
  const projectPrompt = await writePrompt(join(cwd, ".pi", "prompts"), "commit", "Project prompt");

  const userDisabled = trustedSettings(cwd, agentDir);
  await writeFile(join(agentDir, "settings.json"), JSON.stringify({
    skills: ["-skills/collision-skill", "-skills/skip-skill"],
    prompts: ["-prompts/skip.md", "-prompts/commit.md"],
  }));
  await userDisabled.reload();
  const userOff = await openServices(t, { cwd, agentDir, settingsManager: userDisabled });
  assert.equal(userOff.resourceLoader.getSkills().skills.find(item => item.name === "collision-skill")?.filePath, projectSkill);
  assert.equal(names(userOff.resourceLoader, "skills").includes("skip-skill"), false);
  assert.equal(userOff.resourceLoader.getPrompts().prompts.find(item => item.name === "commit")?.filePath, projectPrompt);
  assert.equal(names(userOff.resourceLoader, "prompts").includes("skip"), false);

  // Re-enable the user copy before disabling just the project copy.
  await writeFile(join(agentDir, "settings.json"), "{}");
  const projectDisabled = trustedSettings(cwd, agentDir);
  await mkdir(join(cwd, ".pi"), { recursive: true });
  await writeFile(join(cwd, ".pi", "settings.json"), JSON.stringify({
    skills: ["-skills/collision-skill"],
    prompts: ["-prompts/commit.md"],
  }));
  await projectDisabled.reload();
  const projectOff = await openServices(t, { cwd, agentDir, settingsManager: projectDisabled });
  assert.equal(projectOff.resourceLoader.getSkills().skills.find(item => item.name === "collision-skill")?.description, "user");
  assert.equal(projectOff.resourceLoader.getPrompts().prompts.find(item => item.name === "commit")?.content, "User prompt");

  const restored = SettingsManager.inMemory({}, { projectTrusted: true });
  restored.getGlobalSettings = () => ({ skills: ["!skills/skip-*", "+skills/skip-skill"] });
  restored.getProjectSettings = () => ({});
  const restoredLoader = await openLoader({ cwd, agentDir, settingsManager: restored });
  assert.equal(names(restoredLoader, "skills").includes("skip-skill"), true);
});

test("untrusted projects never read project skills or prompts", async t => {
  const { cwd, agentDir } = await fixture(t);
  await writeSkill(join(agentDir, "skills"), "user-skill", "user");
  await writeSkill(join(cwd, ".pi", "skills"), "project-skill", "project");
  await writeSkill(join(cwd, ".pi", "skills"), "user-skill", "project-collision");
  await writePrompt(join(agentDir, "prompts"), "user", "User prompt");
  await writePrompt(join(cwd, ".pi", "prompts"), "project", "Project prompt");
  const settingsManager = SettingsManager.create(cwd, agentDir, { projectTrusted: false, projectDirName: ".pi" });
  const seen = [];
  const loader = await openLoader({ cwd, agentDir, settingsManager, host: host(seen) });
  assert.deepEqual(names(loader, "skills").sort(), ["user-skill"]);
  assert.equal(loader.getSkills().skills.find(item => item.name === "user-skill")?.description, "user");
  assert.deepEqual(names(loader, "prompts"), ["user"]);
  const requested = seen.flatMap(item => item.paths).map(path => path.replaceAll("\\", "/"));
  assert.equal(requested.some(path => path.includes("/.pi/skills") || path.includes("/.pi/prompts")), false);
  assert.equal(seen.every(item => item.includeDefaults === false), true);
  assert.equal(loader.getSkills().diagnostics.some(item => item.type === "collision"), false);

  const services = await openServices(t, { cwd, agentDir, settingsManager });
  assert.equal(names(services.resourceLoader, "skills").includes("project-skill"), false);
  assert.equal(names(services.resourceLoader, "prompts").includes("project"), false);
});

test("noSkills and noPromptTemplates skip defaults while additional paths still load", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  await mkdir(join(agentDir, "skills"), { recursive: true });
  await writeFile(join(agentDir, "skills", "test-skill.md"),
    "---\nname: test-skill\ndescription: A test skill\n---\nContent\n");
  await writeSkill(join(cwd, ".pi", "skills"), "project-skill", "project");
  await writePrompt(join(agentDir, "prompts"), "hidden", "Hidden prompt\n");
  const extraSkills = join(root, "custom-skills");
  const extraPrompts = join(root, "extra-prompts");
  await mkdir(extraSkills, { recursive: true });
  await writeFile(join(extraSkills, "custom.md"), "---\nname: custom\ndescription: Custom skill\n---\nContent\n");
  await writePrompt(extraPrompts, "extra", "Extra prompt\n");

  const skipped = await openServices(t, {
    cwd, agentDir, resourceLoaderOptions: { noSkills: true, noPromptTemplates: true },
  });
  assert.deepEqual(skipped.resourceLoader.getSkills().skills, []);
  assert.deepEqual(skipped.resourceLoader.getPrompts().prompts, []);

  const extra = await openServices(t, {
    cwd,
    agentDir,
    resourceLoaderOptions: {
      noSkills: true,
      noPromptTemplates: true,
      additionalSkillPaths: [extraSkills],
      additionalPromptTemplatePaths: [extraPrompts],
    },
  });
  assert.deepEqual(names(extra.resourceLoader, "skills"), ["custom"]);
  assert.deepEqual(names(extra.resourceLoader, "prompts"), ["extra"]);
});

test("skillsOverride and promptsOverride use the Pi result signature", async t => {
  const { cwd, agentDir } = await fixture(t);
  await writeSkill(join(agentDir, "skills"), "inbox", "inbox");
  await writePrompt(join(agentDir, "prompts"), "review", "Review the change\n");
  const injected = {
    name: "injected",
    description: "Injected skill",
    filePath: "/fake/path",
    baseDir: "/fake",
    disableModelInvocation: false,
  };
  let skillBase;
  let promptBase;
  const loader = await openLoader({
    cwd,
    agentDir,
    skillsOverride: base => {
      skillBase = base;
      return { skills: [injected], diagnostics: [] };
    },
    promptsOverride: base => {
      promptBase = base;
      return { prompts: [{ name: "override", content: "Override prompt" }], diagnostics: base.diagnostics };
    },
  });
  assert.equal(skillBase.skills.some(skill => skill.name === "inbox"), true);
  assert.equal(Array.isArray(skillBase.diagnostics), true);
  assert.deepEqual(loader.getSkills(), { skills: [injected], diagnostics: [] });
  assert.equal(promptBase.prompts.some(prompt => prompt.name === "review"), true);
  assert.equal(loader.getPrompts().prompts[0].name, "override");

  const services = await openServices(t, {
    cwd,
    agentDir,
    resourceLoaderOptions: {
      skillsOverride: () => ({ skills: [injected], diagnostics: [] }),
      promptsOverride: () => ({ prompts: [{ name: "from-factory" }], diagnostics: [] }),
    },
  });
  assert.equal(services.resourceLoader.getSkills().skills[0]?.name, "injected");
  assert.equal(services.resourceLoader.getPrompts().prompts[0]?.name, "from-factory");
});

test("inner extension loader still requires compiled Kotlin resource methods", async t => {
  const { cwd } = await fixture(t);
  const loader = await createExtensionResourceLoader({ cwd });
  t.after(() => loader.dispose());
  assert.deepEqual(loader.getSkills(), { skills: [], diagnostics: [] });
  assert.deepEqual(loader.getPrompts(), { prompts: [], diagnostics: [] });
});
