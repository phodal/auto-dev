import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, symlink, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import {
  JsDefaultResourceLoader, JsExtensionDiscovery,
} from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { DefaultResourceLoader } from "../coding-agent/js/trusted-resources.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";
import { discoverAndLoadExtensions } from "../coding-agent/js/trusted-extensions.mjs";

if (typeof JsDefaultResourceLoader !== "function" || typeof JsExtensionDiscovery !== "function") {
  throw new Error("Compiled Kotlin resource loader and extension discovery are required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));
const DIRECTORY_LINK = process.platform === "win32" ? "junction" : "dir";

async function fixture(t, prefix = "sdk-package-bounds-") {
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

function commandExt(name) {
  return `export default pi => pi.registerCommand(${JSON.stringify(name)}, { handler: async () => {} });\n`;
}

async function writeSkill(dir, name) {
  const skillDir = join(dir, name);
  await mkdir(skillDir, { recursive: true });
  await writeFile(join(skillDir, "SKILL.md"), `---\nname: ${name}\ndescription: ${name}\n---\n${name}\n`);
}

async function writeOutside(root) {
  const outside = join(root, "outside");
  await mkdir(join(outside, "leaked-skill"), { recursive: true });
  await writeFile(join(outside, "escaped.js"), commandExt("escaped"));
  await writeFile(join(outside, "leaked.md"), "leaked prompt\n");
  await writeSkill(outside, "leaked-skill");
  return outside;
}

async function open(t, options) {
  const loader = new DefaultResourceLoader(options);
  t.after(() => loader.dispose());
  return loader;
}

function commands(loader) {
  return loader.getExtensions().extensions.flatMap(item => [...item.commands.keys()]).sort();
}

function skillNames(loader) {
  return loader.getSkills().skills.map(item => item.name).sort();
}

function promptNames(loader) {
  return loader.getPrompts().prompts.map(item => item.name).sort();
}

function loadedPaths(loader) {
  return [
    ...loader.getExtensions().extensions.map(item => item.path),
    ...loader.getExtensions().errors.map(item => item.path),
  ];
}

test("in-package manifest entries, globs and nested files still load", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const pkg = join(root, "legal-pkg");
  await mkdir(join(pkg, "extensions", "nested"), { recursive: true });
  await mkdir(join(pkg, "prompts"), { recursive: true });
  await writeFile(join(pkg, "extensions", "ok.js"), commandExt("ok"));
  await writeFile(join(pkg, "extensions", "nested", "deep.js"), commandExt("deep"));
  await writeSkill(join(pkg, "skills"), "pkg-skill");
  await writeFile(join(pkg, "prompts", "pkg.md"), "Package prompt\n");
  await writeFile(join(pkg, "package.json"), JSON.stringify({
    name: "legal-pkg", type: "module",
    pi: {
      extensions: ["./extensions/*.js", "./extensions/nested/deep.js"],
      skills: ["./skills/pkg-skill"],
      prompts: ["./prompts/pkg.md"],
    },
  }));
  const loader = await open(t, {
    cwd, agentDir, projectTrusted: true, noThemes: true, noContextFiles: true,
    settingsManager: SettingsManager.inMemory({ packages: [pkg] }, { projectTrusted: true }),
  });
  await loader.reload();
  assert.deepEqual(commands(loader), ["deep", "ok"]);
  assert.deepEqual(skillNames(loader), ["pkg-skill"]);
  assert.deepEqual(promptNames(loader), ["pkg"]);
});

test("manifest parent and absolute paths cannot leave the package root", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const outside = await writeOutside(root);
  const pkg = join(root, "escape-pkg");
  await mkdir(join(pkg, "extensions"), { recursive: true });
  await writeFile(join(pkg, "extensions", "ok.js"), commandExt("ok"));
  await writeFile(join(pkg, "package.json"), JSON.stringify({
    name: "escape-pkg", type: "module",
    pi: {
      extensions: ["../outside/escaped.js", join(outside, "escaped.js"), "./extensions/ok.js"],
      skills: ["../outside/leaked-skill", join(outside, "leaked-skill")],
      prompts: ["../outside/leaked.md", join(outside, "leaked.md")],
    },
  }));
  const loader = await open(t, {
    cwd, agentDir, projectTrusted: true, noThemes: true, noContextFiles: true,
    settingsManager: SettingsManager.inMemory({ packages: [pkg] }, { projectTrusted: true }),
  });
  await loader.reload();
  assert.deepEqual(commands(loader), ["ok"]);
  assert.deepEqual(skillNames(loader), []);
  assert.deepEqual(promptNames(loader), []);
  assert.equal(loadedPaths(loader).some(path => path.startsWith(outside)), false);
});

test("manifest globs and direct paths cannot follow symlinks out of the package", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const outside = await writeOutside(root);
  const pkg = join(root, "symlink-pkg");
  await mkdir(join(pkg, "extensions"), { recursive: true });
  await mkdir(join(pkg, "skills"), { recursive: true });
  await writeFile(join(pkg, "extensions", "ok.js"), commandExt("ok"));
  await writeSkill(join(pkg, "skills"), "pkg-skill");
  await symlink(join(outside, "escaped.js"), join(pkg, "extensions", "link.js"));
  await symlink(join(outside, "leaked-skill"), join(pkg, "skills", "leaked-skill"), DIRECTORY_LINK);
  await symlink(outside, join(pkg, "out-dir"), DIRECTORY_LINK);
  await writeFile(join(pkg, "package.json"), JSON.stringify({
    name: "symlink-pkg", type: "module",
    pi: {
      extensions: ["./extensions/*.js", "./extensions/link.js", "./out-dir/escaped.js"],
      skills: ["./skills", "./skills/leaked-skill", "./out-dir/leaked-skill"],
    },
  }));
  const loader = await open(t, {
    cwd, agentDir, projectTrusted: true, noPromptTemplates: true, noThemes: true, noContextFiles: true,
    settingsManager: SettingsManager.inMemory({ packages: [pkg] }, { projectTrusted: true }),
  });
  await loader.reload();
  assert.deepEqual(commands(loader), ["ok"]);
  assert.deepEqual(skillNames(loader), ["pkg-skill"]);
  assert.equal(loadedPaths(loader).some(path => path.includes("escaped") || path.includes("link.js")), false);
});

test("in-package directory symlink remains visible to manifest globs", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const pkg = join(root, "linked-pkg");
  await mkdir(join(pkg, "plugins", "local", "skills"), { recursive: true });
  await mkdir(join(pkg, "linked-plugin-source", "skills"), { recursive: true });
  await writeSkill(join(pkg, "plugins", "local", "skills"), "local-skill");
  await writeSkill(join(pkg, "linked-plugin-source", "skills"), "linked-skill");
  await symlink(join(pkg, "linked-plugin-source"), join(pkg, "plugins", "linked"), DIRECTORY_LINK);
  await writeFile(join(pkg, "package.json"), JSON.stringify({
    name: "linked-pkg",
    pi: { skills: ["./plugins/*/skills", "./plugins/linked/skills"] },
  }));
  const loader = await open(t, {
    cwd, agentDir, projectTrusted: true, noExtensions: true, noPromptTemplates: true,
    noThemes: true, noContextFiles: true,
    settingsManager: SettingsManager.inMemory({ packages: [pkg] }, { projectTrusted: true }),
  });
  await loader.reload();
  assert.deepEqual(skillNames(loader), ["linked-skill", "local-skill"]);
});

test("directory loops inside a package terminate and keep legal files", { timeout: 8000 }, async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const pkg = join(root, "loop-pkg");
  await mkdir(join(pkg, "extensions"), { recursive: true });
  await mkdir(join(pkg, "skills", "pkg-skill"), { recursive: true });
  await writeFile(join(pkg, "extensions", "ok.js"), commandExt("ok"));
  await writeSkill(join(pkg, "skills"), "pkg-skill");
  await symlink(join(pkg, "extensions"), join(pkg, "extensions", "loop"), DIRECTORY_LINK);
  await symlink(join(pkg, "skills"), join(pkg, "skills", "loop"), DIRECTORY_LINK);
  await writeFile(join(pkg, "package.json"), JSON.stringify({
    name: "loop-pkg", type: "module",
    pi: { extensions: ["./extensions/**/*.js"], skills: ["./skills"] },
  }));
  const loader = await open(t, {
    cwd, agentDir, projectTrusted: true, noPromptTemplates: true, noThemes: true, noContextFiles: true,
    settingsManager: SettingsManager.inMemory({ packages: [pkg] }, { projectTrusted: true }),
  });
  await loader.reload();
  assert.deepEqual(commands(loader), ["ok"]);
  assert.deepEqual(skillNames(loader), ["pkg-skill"]);
});

test("packageExtensionEntries and resolveEntries reject escaped package files", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const outside = await writeOutside(root);
  const discovered = join(agentDir, "extensions", "escape-pack");
  await mkdir(join(agentDir, "extensions"), { recursive: true });
  await mkdir(discovered, { recursive: true });
  await writeFile(join(discovered, "ok.js"), commandExt("ok"));
  await writeFile(join(discovered, "package.json"), JSON.stringify({
    pi: { extensions: ["../../../outside/escaped.js", "./ok.js"] },
  }));
  const linked = join(agentDir, "extensions", "linked-index");
  await mkdir(linked, { recursive: true });
  await symlink(join(outside, "escaped.js"), join(linked, "index.js"));
  const loader = await open(t, {
    cwd, agentDir, projectTrusted: true, noSkills: true, noPromptTemplates: true,
    noThemes: true, noContextFiles: true,
  });
  await loader.reload();
  assert.deepEqual(commands(loader), ["ok"]);
  assert.equal(loadedPaths(loader).some(path => path.startsWith(outside)), false);

  const explicit = join(root, "explicit-pack");
  await mkdir(explicit, { recursive: true });
  await writeFile(join(explicit, "keep.js"), commandExt("keep"));
  await symlink(join(outside, "escaped.js"), join(explicit, "alias.js"));
  await writeFile(join(explicit, "package.json"), JSON.stringify({
    pi: { extensions: ["../outside/escaped.js", "./alias.js", "./keep.js"] },
  }));
  const discoveredExplicit = await discoverAndLoadExtensions([explicit], cwd, agentDir);
  t.after(() => discoveredExplicit.dispose());
  assert.deepEqual(
    discoveredExplicit.extensions.flatMap(item => [...item.commands.keys()]).sort(),
    ["keep", "ok"],
  );
});

test("symlink package roots, extension roots and explicit user paths still load", async t => {
  const { root, cwd, agentDir } = await fixture(t);
  const realPkg = join(root, "real-pkg");
  await mkdir(join(realPkg, "extensions"), { recursive: true });
  await writeFile(join(realPkg, "extensions", "pnpm.js"), commandExt("pnpm"));
  await writeFile(join(realPkg, "package.json"), JSON.stringify({
    name: "real-pkg", type: "module", pi: { extensions: ["./extensions/pnpm.js"] },
  }));
  const linkedPkg = join(root, "pnpm-pkg");
  await symlink(realPkg, linkedPkg, DIRECTORY_LINK);

  const shared = join(root, "shared-extensions");
  await mkdir(shared, { recursive: true });
  await writeFile(join(shared, "shared.js"), commandExt("shared"));
  await mkdir(join(agentDir), { recursive: true });
  await symlink(shared, join(agentDir, "extensions"), DIRECTORY_LINK);
  await mkdir(join(cwd, ".pi"), { recursive: true });
  await symlink(shared, join(cwd, ".pi", "extensions"), DIRECTORY_LINK);

  const outside = await writeOutside(root);
  const userExt = join(outside, "escaped.js");
  const loader = await open(t, {
    cwd, agentDir, projectTrusted: true, noSkills: true, noPromptTemplates: true,
    noThemes: true, noContextFiles: true,
    additionalExtensionPaths: [userExt],
    settingsManager: SettingsManager.inMemory({
      packages: [linkedPkg],
      extensions: [userExt],
    }, { projectTrusted: true }),
  });
  await loader.reload();
  assert.equal(commands(loader).includes("pnpm"), true);
  assert.equal(commands(loader).includes("shared"), true);
  assert.equal(commands(loader).includes("escaped"), true);
});
