import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createAgentSessionFromServices, createAgentSessionServices } from "../coding-agent/js/runtime.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";
import { createAgentSessionFromServices as trustedFromServices } from "../coding-agent/js/trusted-local.mjs";

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const model = { provider: "local", id: "demo", api: "test", reasoning: false, contextWindow: 4096 };

async function fixture(t) {
  await mkdir(workspace, { recursive: true });
  const cwd = await mkdtemp(join(workspace, "sdk-service-resources-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

async function writePrompt(dir, name, body) {
  await mkdir(dir, { recursive: true });
  await writeFile(join(dir, name + ".md"), body);
}

async function writeSkill(dir, name) {
  const skillDir = join(dir, name);
  await mkdir(skillDir, { recursive: true });
  await writeFile(join(skillDir, "SKILL.md"), `---\nname: ${name}\ndescription: ${name} skill\n---\nUse ${name}.\n`);
}

function names(loader, kind) {
  return (kind === "skills" ? loader.getSkills().skills : loader.getPrompts().prompts).map(item => item.name);
}

test("service factory loads agentDir prompts and skills, then reloads edits and settings filters", async t => {
  const cwd = await fixture(t);
  const agentDir = join(cwd, "agent");
  await writePrompt(join(agentDir, "prompts"), "review", "Review the change\n");
  await writeSkill(join(agentDir, "skills"), "inbox");
  const stray = join(cwd, "home-decoy", "prompts");
  await writePrompt(stray, "home", "Should stay unread\n");

  const services = await createAgentSessionServices({ cwd, agentDir });
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  assert.deepEqual(names(services.resourceLoader, "prompts"), ["review"]);
  assert.deepEqual(names(services.resourceLoader, "skills"), ["inbox"]);
  assert.equal(names(services.resourceLoader, "prompts").includes("home"), false);

  await writePrompt(join(agentDir, "prompts"), "notes", "Collect notes\n");
  await services.resourceLoader.reload();
  assert.deepEqual(names(services.resourceLoader, "prompts").sort(), ["notes", "review"]);

  await writeFile(join(agentDir, "settings.json"), JSON.stringify({ prompts: ["-prompts/review.md"] }));
  await services.settingsManager.reload();
  await services.resourceLoader.reload();
  assert.deepEqual(names(services.resourceLoader, "prompts"), ["notes"]);
});

test("disable flags skip defaults while additional paths still load", async t => {
  const cwd = await fixture(t);
  const agentDir = join(cwd, "agent");
  await writePrompt(join(agentDir, "prompts"), "hidden", "Hidden prompt\n");
  await writeSkill(join(agentDir, "skills"), "hidden");
  const extraPrompts = join(cwd, "extra-prompts");
  const extraSkills = join(cwd, "extra-skills");
  await writePrompt(extraPrompts, "extra", "Extra prompt\n");
  await writeSkill(extraSkills, "extra");

  const services = await createAgentSessionServices({
    cwd,
    agentDir,
    resourceLoaderOptions: {
      noSkills: true,
      noPromptTemplates: true,
      additionalSkillPaths: [extraSkills],
      additionalPromptTemplatePaths: [extraPrompts],
    },
  });
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  assert.deepEqual(names(services.resourceLoader, "skills"), ["extra"]);
  assert.deepEqual(names(services.resourceLoader, "prompts"), ["extra"]);
});

test("session reload applies updated prompt settings from disk", async t => {
  const cwd = await fixture(t);
  const agentDir = join(cwd, "agent");
  await writePrompt(join(agentDir, "prompts"), "test", "Echo test prompt\n");
  const services = await createAgentSessionServices({
    cwd, agentDir, resourceLoaderOptions: { noSkills: true },
  });
  t.after(() => services.modelRuntime.dispose());
  t.after(() => services.resourceLoader.dispose());
  const { session } = await trustedFromServices({
    services, sessionManager: SessionManager.inMemory(cwd), model,
  });
  t.after(() => session.dispose());
  assert.equal(session.promptTemplates.map(prompt => prompt.name).includes("test"), true);

  await writeFile(join(agentDir, "settings.json"), JSON.stringify({ prompts: ["-prompts/test.md"] }, null, 2) + "\n");
  await session.reload();
  assert.deepEqual(services.settingsManager.getGlobalSettings().prompts, ["-prompts/test.md"]);
  assert.equal(session.promptTemplates.map(prompt => prompt.name).includes("test"), false);
});

test("injected resource loaders stay caller-owned and settings reload still runs first", async t => {
  const cwd = await fixture(t);
  const settingsManager = SettingsManager.inMemory();
  let reloads = 0;
  const reload = settingsManager.reload.bind(settingsManager);
  settingsManager.reload = async () => { reloads += 1; return reload(); };
  const resourceLoader = {
    getExtensions: () => ({ extensions: [], errors: [], runtime: { pendingProviderRegistrations: [],
      pendingNativeProviderRegistrations: [], pendingVirtualModelRegistrations: [], flagValues: new Map() } }),
    getSkills: () => ({ skills: [{ name: "kept" }], diagnostics: [] }),
    getPrompts: () => ({ prompts: [{ name: "kept" }], diagnostics: [] }),
  };
  const services = await createAgentSessionServices({ cwd, agentDir: cwd, settingsManager, resourceLoader });
  t.after(() => services.modelRuntime.dispose());
  assert.equal(services.resourceLoader, resourceLoader);
  assert.equal(reloads, 1);
  const created = await createAgentSessionFromServices({
    services, sessionManager: SessionManager.inMemory(cwd), model,
  });
  t.after(() => created.session.dispose());
  assert.equal(created.session.resourceLoader.getPrompts().prompts[0].name, "kept");
});
