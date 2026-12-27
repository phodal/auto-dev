import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, symlink, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { JsDefaultResourceLoader } from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { DefaultResourceLoader } from "../coding-agent/js/trusted-resources.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";

if (typeof JsDefaultResourceLoader !== "function") {
  throw new Error("Compiled Kotlin resource loader is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const DIRECTORY_LINK = process.platform === "win32" ? "junction" : "dir";
const QUIET = {
  noExtensions: true, noPromptTemplates: true, noThemes: true, noContextFiles: true,
};

async function fixture(t, prefix = "sdk-package-local-") {
  await mkdir(workspace, { recursive: true });
  const root = await mkdtemp(join(workspace, prefix));
  t.after(() => rm(root, { recursive: true, force: true }));
  const cwd = join(root, "project");
  const agentDir = join(root, "agent");
  const homeDir = join(root, "home");
  await mkdir(cwd, { recursive: true });
  await mkdir(agentDir, { recursive: true });
  await mkdir(homeDir, { recursive: true });
  return { root, cwd, agentDir, homeDir };
}

async function writeSkill(dir, name) {
  const skillDir = join(dir, name);
  await mkdir(skillDir, { recursive: true });
  const filePath = join(skillDir, "SKILL.md");
  await writeFile(filePath, `---\nname: ${name}\ndescription: ${name}\n---\n${name}\n`);
  return filePath;
}

async function writeMarkdown(filePath, name) {
  await mkdir(join(filePath, ".."), { recursive: true });
  await writeFile(filePath, `---\nname: ${name}\ndescription: ${name}\n---\n${name}\n`);
  return filePath;
}

async function open(t, options) {
  const loader = new DefaultResourceLoader(options);
  t.after(() => loader.dispose());
  await loader.reload();
  return loader;
}

function skill(loader, name) {
  return loader.getSkills().skills.find(item => item.name === name);
}

function skillNames(loader) {
  return loader.getSkills().skills.map(item => item.name).sort();
}

function trustedMemory(settings = {}) {
  return SettingsManager.inMemory(settings, { projectTrusted: true });
}

test("user .pi/agent skills keep agentDir metadata", async t => {
  const { cwd, agentDir, homeDir } = await fixture(t);
  const skillPath = await writeSkill(join(agentDir, "skills"), "user-pi");
  const loader = await open(t, {
    cwd, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory(),
  });
  const found = skill(loader, "user-pi");
  assert.equal(found?.filePath, skillPath);
  assert.equal(found?.sourceInfo.source, "auto");
  assert.equal(found?.sourceInfo.scope, "user");
  assert.equal(found?.sourceInfo.baseDir, agentDir);
});

test("project .pi skills keep project baseDir metadata", async t => {
  const { cwd, agentDir, homeDir } = await fixture(t);
  const projectBase = join(cwd, ".pi");
  const skillPath = await writeSkill(join(projectBase, "skills"), "project-pi");
  const loader = await open(t, {
    cwd, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory(),
  });
  const found = skill(loader, "project-pi");
  assert.equal(found?.filePath, skillPath);
  assert.equal(found?.sourceInfo.source, "auto");
  assert.equal(found?.sourceInfo.scope, "project");
  assert.equal(found?.sourceInfo.baseDir, projectBase);
});

test("explicit homeDir loads user ~/.agents skills with ~/.agents baseDir", async t => {
  const { cwd, agentDir, homeDir } = await fixture(t);
  const agentsBase = join(homeDir, ".agents");
  const skillPath = await writeSkill(join(agentsBase, "skills"), "user-agents");
  const loader = await open(t, {
    cwd, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory(),
  });
  const found = skill(loader, "user-agents");
  assert.equal(found?.filePath, skillPath);
  assert.equal(found?.sourceInfo.source, "auto");
  assert.equal(found?.sourceInfo.scope, "user");
  assert.equal(found?.sourceInfo.baseDir, agentsBase);
});

test("omitted homeDir does not scan a fixture home or the process home", async t => {
  const { cwd, agentDir, homeDir } = await fixture(t);
  await writeSkill(join(homeDir, ".agents", "skills"), "hidden-home");
  const loader = await open(t, {
    cwd, agentDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory(),
  });
  assert.equal(skillNames(loader).includes("hidden-home"), false);
});

test("each project .agents directory is the skill baseDir", async t => {
  const { root, agentDir, homeDir } = await fixture(t);
  const repoRoot = join(root, "repo");
  const nestedCwd = join(repoRoot, "packages", "feature");
  await mkdir(nestedCwd, { recursive: true });
  await mkdir(join(repoRoot, ".git"), { recursive: true });
  const repoAgents = join(repoRoot, ".agents");
  const packageAgents = join(repoRoot, "packages", ".agents");
  const repoSkill = await writeSkill(join(repoAgents, "skills"), "repo");
  const packageSkill = await writeSkill(join(packageAgents, "skills"), "package");
  const loader = await open(t, {
    cwd: nestedCwd, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory(),
  });
  assert.equal(skill(loader, "repo")?.filePath, repoSkill);
  assert.equal(skill(loader, "repo")?.sourceInfo.scope, "project");
  assert.equal(skill(loader, "repo")?.sourceInfo.baseDir, repoAgents);
  assert.equal(skill(loader, "package")?.filePath, packageSkill);
  assert.equal(skill(loader, "package")?.sourceInfo.baseDir, packageAgents);
});

test("ancestor .agents scan stops at the git root", async t => {
  const { root, agentDir, homeDir } = await fixture(t);
  const repoRoot = join(root, "repo");
  const nestedCwd = join(repoRoot, "packages", "feature");
  await mkdir(nestedCwd, { recursive: true });
  await mkdir(join(repoRoot, ".git"), { recursive: true });
  await writeSkill(join(root, ".agents", "skills"), "above-repo");
  await writeSkill(join(repoRoot, ".agents", "skills"), "repo-root");
  await writeSkill(join(repoRoot, "packages", ".agents", "skills"), "nested");
  const loader = await open(t, {
    cwd: nestedCwd, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory(),
  });
  assert.deepEqual(skillNames(loader), ["nested", "repo-root"]);
});

test("a .git file also bounds ancestor skill discovery", async t => {
  const { root, agentDir, homeDir } = await fixture(t);
  const repoRoot = join(root, "worktree");
  const nestedCwd = join(repoRoot, "src");
  await mkdir(nestedCwd, { recursive: true });
  await writeFile(join(repoRoot, ".git"), "gitdir: /unused\n");
  await writeSkill(join(root, ".agents", "skills"), "above-file");
  await writeSkill(join(repoRoot, ".agents", "skills"), "inside-file");
  const loader = await open(t, {
    cwd: nestedCwd, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory(),
  });
  assert.deepEqual(skillNames(loader), ["inside-file"]);
});

test("non-git cwd scans ancestor .agents skills", async t => {
  const { root, agentDir, homeDir } = await fixture(t);
  const nestedCwd = join(root, "non-repo", "a", "b");
  await mkdir(nestedCwd, { recursive: true });
  await writeSkill(join(root, "non-repo", ".agents", "skills"), "root-skill");
  await writeSkill(join(root, "non-repo", "a", ".agents", "skills"), "middle-skill");
  const loader = await open(t, {
    cwd: nestedCwd, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory(),
  });
  assert.equal(skillNames(loader).includes("root-skill"), true);
  assert.equal(skillNames(loader).includes("middle-skill"), true);
});

test(".agents skills ignore root markdown and keep nested markdown", async t => {
  const { root, agentDir, homeDir } = await fixture(t);
  const cwd = join(root, "work");
  await mkdir(cwd, { recursive: true });
  const agentsSkills = join(root, ".agents", "skills");
  await writeMarkdown(join(agentsSkills, "root-file.md"), "root-file");
  await writeSkill(agentsSkills, "nested-skill");
  await writeMarkdown(join(agentsSkills, "third-party", "child-skill.md"), "child-skill");
  await writeMarkdown(join(agentsSkills, "third-party", "vendor", "pack", "deep-skill.md"), "deep-skill");
  const loader = await open(t, {
    cwd, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory(),
  });
  assert.deepEqual(skillNames(loader), ["child-skill", "deep-skill", "nested-skill"]);
});

test("home .agents skills stay user-scoped when cwd is under home outside git", async t => {
  const { agentDir, homeDir } = await fixture(t);
  const cwd = join(homeDir, "scratch", "nested");
  await mkdir(cwd, { recursive: true });
  const skillPath = await writeSkill(join(homeDir, ".agents", "skills"), "home-skill");
  const loader = await open(t, {
    cwd, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory(),
  });
  const matches = loader.getSkills().skills.filter(item => item.filePath === skillPath);
  assert.equal(matches.length, 1);
  assert.equal(matches[0].sourceInfo.scope, "user");
  assert.equal(matches[0].sourceInfo.source, "auto");
  assert.equal(matches[0].sourceInfo.baseDir, join(homeDir, ".agents"));
});

test("user agent skills symlink to ~/.agents is loaded once", async t => {
  const { agentDir, homeDir } = await fixture(t);
  const agentsSkills = join(homeDir, ".agents", "skills");
  await writeSkill(agentsSkills, "foo");
  await symlink(agentsSkills, join(agentDir, "skills"), DIRECTORY_LINK);
  const loader = await open(t, {
    cwd: homeDir, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory(),
  });
  const found = loader.getSkills().skills.filter(item => item.name === "foo");
  assert.equal(found.length, 1);
  assert.equal(found[0].sourceInfo.scope, "user");
});

test("explicit homeDir expands tilde include, glob exclude and exact exclude", async t => {
  const { agentDir, homeDir } = await fixture(t);
  const cwd = join(homeDir, "project");
  await mkdir(cwd, { recursive: true });
  const skillsDir = join(homeDir, "extra", "skills");
  await writeSkill(skillsDir, "keep");
  await writeSkill(skillsDir, "glob-excluded");
  await writeSkill(skillsDir, "exact-excluded");
  const loader = await open(t, {
    cwd, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory({
      skills: ["~/extra/skills", "!~/extra/skills/glob-*", "-~/extra/skills/exact-excluded"],
    }),
  });
  assert.deepEqual(skillNames(loader), ["keep"]);
});

test("tilde settings stay unresolved when homeDir is omitted", async t => {
  const { cwd, agentDir, homeDir } = await fixture(t);
  await writeSkill(join(homeDir, "extra", "skills"), "tilde-skill");
  const loader = await open(t, {
    cwd, agentDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory({ skills: ["~/extra/skills"] }),
  });
  assert.equal(skillNames(loader).includes("tilde-skill"), false);
});

test("untrusted projects skip project files and still load user home skills", async t => {
  const { cwd, agentDir, homeDir } = await fixture(t);
  await writeSkill(join(cwd, ".pi", "skills"), "project-pi");
  await writeSkill(join(cwd, ".agents", "skills"), "project-agents");
  await writeSkill(join(agentDir, "skills"), "user-pi");
  await writeSkill(join(homeDir, ".agents", "skills"), "user-agents");
  const secret = join(cwd, "secret-pkg");
  await writeSkill(join(secret, "skills"), "secret");
  await writeFile(join(secret, "package.json"), JSON.stringify({ name: "secret-pkg" }));
  await mkdir(join(cwd, ".pi"), { recursive: true });
  await writeFile(join(cwd, ".pi", "settings.json"), JSON.stringify({ packages: [secret] }));
  const loader = await open(t, {
    cwd, agentDir, homeDir, ...QUIET,
    settingsManager: SettingsManager.create(cwd, agentDir, {
      projectTrusted: false, projectDirName: ".pi",
    }),
  });
  assert.deepEqual(skillNames(loader), ["user-agents", "user-pi"]);
});

test("skill .gitignore hides ignored directories and parent ignore does not hide .pi", async t => {
  const { cwd, agentDir, homeDir } = await fixture(t);
  const skillsDir = join(agentDir, "skills");
  await mkdir(skillsDir, { recursive: true });
  await writeFile(join(skillsDir, ".gitignore"), "skipped\n");
  await writeSkill(skillsDir, "good-skill");
  await writeSkill(join(skillsDir, "skipped"), "bad-skill");
  await writeFile(join(cwd, ".gitignore"), ".pi\n");
  const projectSkill = await writeSkill(join(cwd, ".pi", "skills"), "auto-skill");
  const loader = await open(t, {
    cwd, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory({ skills: ["skills"] }),
  });
  assert.equal(skillNames(loader).includes("good-skill"), true);
  assert.equal(skillNames(loader).includes("bad-skill"), false);
  assert.equal(skill(loader, "auto-skill")?.filePath, projectSkill);
});

test("symlinked user and project resources resolve once with project scope", async t => {
  const { root, cwd, agentDir, homeDir } = await fixture(t);
  const sharedSkills = join(root, "shared-skills");
  await writeSkill(sharedSkills, "shared-skill");
  await mkdir(join(cwd, ".pi"), { recursive: true });
  await symlink(sharedSkills, join(agentDir, "skills"), DIRECTORY_LINK);
  await symlink(sharedSkills, join(cwd, ".pi", "skills"), DIRECTORY_LINK);
  const loader = await open(t, {
    cwd, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: trustedMemory(),
  });
  const found = loader.getSkills().skills.filter(item => item.name === "shared-skill");
  assert.equal(found.length, 1);
  assert.equal(found[0].sourceInfo.scope, "project");
});

test("local settings paths resolve from agentDir and project .pi", async t => {
  const { cwd, agentDir, homeDir } = await fixture(t);
  const userSkill = await writeSkill(join(agentDir, "custom-skills"), "settings-user");
  const projectSkill = await writeSkill(join(cwd, ".pi", "custom-skills"), "settings-project");
  await mkdir(join(cwd, ".pi"), { recursive: true });
  await writeFile(join(agentDir, "settings.json"), JSON.stringify({
    skills: ["custom-skills"],
  }));
  await writeFile(join(cwd, ".pi", "settings.json"), JSON.stringify({
    skills: ["custom-skills"],
  }));
  const loader = await open(t, {
    cwd, agentDir, homeDir, projectTrusted: true, ...QUIET,
    settingsManager: SettingsManager.create(cwd, agentDir, {
      projectTrusted: true, projectDirName: ".pi",
    }),
  });
  assert.equal(skill(loader, "settings-user")?.filePath, userSkill);
  assert.equal(skill(loader, "settings-project")?.filePath, projectSkill);
});
