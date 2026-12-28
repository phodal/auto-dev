import assert from "node:assert/strict";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { join, relative } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import * as kotlin from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";
import { DefaultPackageManager, parseGitUrl } from "../coding-agent/js/package-manager.mjs";
import { SettingsManager } from "../coding-agent/js/settings.mjs";

if (typeof kotlin.JsDefaultPackageManager !== "function" || typeof kotlin.parseGitUrl !== "function") {
  throw new Error("Compiled Kotlin JsDefaultPackageManager is required");
}

const workspace = fileURLToPath(new URL("../../build/", import.meta.url));

async function fixture(t, prefix = "sdk-package-manager-") {
  await mkdir(workspace, { recursive: true });
  const root = await mkdtemp(join(workspace, prefix));
  t.after(() => rm(root, { recursive: true, force: true }));
  const cwd = join(root, "project");
  const agentDir = join(root, "agent");
  await mkdir(cwd, { recursive: true });
  await mkdir(agentDir, { recursive: true });
  return { root, cwd, agentDir };
}

function piSettings(trusted = true) {
  const layers = { global: { packages: [] }, project: { packages: [] } };
  return {
    isProjectTrusted: () => trusted,
    getGlobalSettings: () => layers.global,
    getProjectSettings: () => trusted ? layers.project : {},
    setPackages(packages) { layers.global = { ...layers.global, packages }; },
    setProjectPackages(packages) {
      if (!trusted) throw new Error("Project is not trusted; refusing to write project settings");
      layers.project = { ...layers.project, packages };
    },
  };
}

function kotlinSettings(trusted = true) {
  const store = { global: "{}", project: "{}" };
  return new kotlin.JsSettingsManager(
    (scope) => [store[scope] ?? null, null],
    (scope, transform) => {
      const next = transform(store[scope] ?? null);
      if (next != null) store[scope] = next;
      return null;
    },
    () => null,
    trusted,
  );
}

function manager(cwd, agentDir, settingsManager, extra = {}) {
  return new DefaultPackageManager({ cwd, agentDir, settingsManager, ...extra });
}

test("parseGitUrl matches Pi protocol, shorthand and unsafe cases", () => {
  assert.deepEqual(parseGitUrl("https://github.com/user/repo"), {
    type: "git", host: "github.com", path: "user/repo", repo: "https://github.com/user/repo", pinned: false,
  });
  assert.equal(parseGitUrl("ssh://git@github.com/user/repo")?.repo, "ssh://git@github.com/user/repo");
  assert.equal(parseGitUrl("https://github.com/user/repo@v1.0.0")?.ref, "v1.0.0");
  assert.equal(parseGitUrl("git:git@github.com:user/repo")?.repo, "git@github.com:user/repo");
  assert.equal(parseGitUrl("git:github.com/user/repo")?.repo, "https://github.com/user/repo");
  assert.equal(parseGitUrl("git:git@github.com:user/repo@v1.0.0")?.ref, "v1.0.0");
  for (const source of [
    "git:git@evil.example:../../victim/repo",
    "https://evil.example/..%2F..%2Fvictim/repo",
    "https://evil.example/..%2F..%2Fvictim/repo%",
    "git:git@evil.example:/absolute/repo",
    "git:git@evil.example:user\\repo/name",
    "git:git@evil.example:user/repo\0name",
  ]) {
    assert.equal(parseGitUrl(source), null, source);
  }
  assert.equal(parseGitUrl("git@github.com:user/repo"), null);
  assert.equal(parseGitUrl("github.com/user/repo"), null);
  assert.equal(parseGitUrl("user/repo"), null);
});

test("parseSource and identity follow Pi ssh and https cases", async t => {
  const { cwd, agentDir } = await fixture(t);
  const pm = manager(cwd, agentDir, piSettings());
  const https = pm.parseSource("https://github.com/user/repo");
  assert.equal(https.type, "git");
  assert.equal(https.host, "github.com");
  assert.equal(https.path, "user/repo");
  const ssh = pm.parseSource("ssh://git@github.com/user/repo");
  assert.equal(ssh.repo, "ssh://git@github.com/user/repo");
  const scp = pm.parseSource("git:git@github.com:user/repo");
  assert.equal(scp.repo, "git@github.com:user/repo");
  assert.equal(scp.pinned, false);
  assert.equal(pm.parseSource("git:github.com/user/repo").path, "user/repo");
  assert.equal(pm.parseSource("git:git@github.com:user/repo@v1.0.0").pinned, true);
  assert.equal(pm.parseSource("git@github.com:user/repo").type, "local");
  assert.equal(pm.parseSource("github.com/user/repo").type, "local");
  assert.equal(pm.parseSource("npm:@scope/pkg@1.2.3").pinned, true);
  assert.equal(pm.parseSource("npm:@scope/pkg@^1.2.3").pinned, false);
  assert.equal(pm.parseSource("./packages/agent-timers").path, "./packages/agent-timers");
  const identity = pm.getPackageIdentity("git:git@github.com:user/repo");
  assert.equal(identity, "git:github.com/user/repo");
  assert.equal(identity, pm.getPackageIdentity("https://github.com/user/repo"));
  assert.equal(identity, pm.getPackageIdentity("ssh://git@github.com/user/repo"));
});

test("settings writes accept Pi-like, JS and Kotlin settings", async t => {
  const { cwd, agentDir } = await fixture(t);
  const pkgDir = join(cwd, "packages", "local-global-pkg");
  await mkdir(join(pkgDir, "extensions"), { recursive: true });
  await writeFile(join(pkgDir, "extensions", "index.ts"), "export default function() {}\n");

  for (const settings of [
    piSettings(),
    SettingsManager.inMemory({}, { projectTrusted: true }),
    kotlinSettings(true),
  ]) {
    const pm = manager(cwd, agentDir, settings);
    assert.equal(pm.addSourceToSettings("./packages/local-global-pkg"), true);
    const stored = typeof settings.getGlobalSettings === "function"
      ? settings.getGlobalSettings().packages[0]
      : JSON.parse(settings.snapshot("global")).packages[0];
    const expectedRel = relative(agentDir, pkgDir);
    assert.equal(stored, expectedRel.startsWith(".") ? expectedRel : `./${expectedRel}`);
    assert.equal(pm.addSourceToSettings("git:github.com/user/repo@v1"), true);
    assert.equal(pm.addSourceToSettings("git:github.com/user/repo@v1"), false);
    assert.equal(pm.addSourceToSettings("git:github.com/user/repo@v2"), true);
    assert.equal(pm.removeSourceFromSettings(`${pkgDir}/`), true);
  }
});

test("project local packages stay relative to .pi and preserve filters", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = piSettings();
  const pm = manager(cwd, agentDir, settings);
  const pkgDir = join(cwd, "project-local-pkg");
  await mkdir(join(pkgDir, "extensions"), { recursive: true });
  await writeFile(join(pkgDir, "extensions", "index.ts"), "export default function() {}\n");
  assert.equal(pm.addSourceToSettings("./project-local-pkg", { local: true }), true);
  const rel = relative(join(cwd, ".pi"), pkgDir);
  assert.equal(settings.getProjectSettings().packages[0], rel.startsWith(".") ? rel : `./${rel}`);

  settings.setPackages([{
    source: "git:github.com/user/repo@v1",
    extensions: ["extensions/main.ts"],
    skills: [],
    prompts: ["prompts/review.md"],
    themes: ["themes/dark.json"],
  }]);
  assert.equal(pm.addSourceToSettings("git:github.com/user/repo@v2"), true);
  assert.deepEqual(settings.getGlobalSettings().packages, [{
    source: "git:github.com/user/repo@v2",
    extensions: ["extensions/main.ts"],
    skills: [],
    prompts: ["prompts/review.md"],
    themes: ["themes/dark.json"],
  }]);
});

test("getInstalledPath reads managed caches and rejects git path escape", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = SettingsManager.inMemory({}, { projectTrusted: true });
  const pm = manager(cwd, agentDir, settings);
  const localPkg = join(agentDir, "local-pkg");
  await mkdir(localPkg, { recursive: true });
  assert.equal(pm.getInstalledPath(localPkg, "user"), localPkg);

  const npmRoot = join(agentDir, "npm", "node_modules", "left-pad");
  await mkdir(npmRoot, { recursive: true });
  await writeFile(join(npmRoot, "package.json"), JSON.stringify({ name: "left-pad", version: "1.0.0" }));
  assert.equal(pm.getInstalledPath("npm:left-pad", "user"), npmRoot);
  assert.equal(pm.getInstalledPath("npm:missing-pad", "user"), undefined);

  const gitRoot = join(agentDir, "git", "github.com", "user", "repo");
  await mkdir(gitRoot, { recursive: true });
  assert.equal(pm.getInstalledPath("https://github.com/user/repo", "user"), gitRoot);

  const traversal = {
    type: "git", repo: "git@evil.example:../../victim/repo", host: "evil.example",
    path: "../../victim/repo", pinned: false,
  };
  for (const scope of ["user", "project", "temporary"]) {
    assert.throws(() => pm.getGitInstallPath(traversal, scope), /outside package install root/);
  }
});

test("resolve uses local packages and does not install missing remotes", async t => {
  const { cwd, agentDir } = await fixture(t);
  const pkgDir = join(cwd, "local-ext-pkg");
  await mkdir(join(pkgDir, "extensions"), { recursive: true });
  await writeFile(join(pkgDir, "extensions", "main.ts"), "export default function() {}\n");
  const settings = SettingsManager.inMemory({ packages: [pkgDir] }, { projectTrusted: true });
  const pm = manager(cwd, agentDir, settings, { builtinExtensions: ["mcp"] });
  const resolved = await pm.resolve();
  assert.equal(resolved.extensions.some(item => item.path.endsWith("main.ts") && item.enabled), true);
  assert.equal(resolved.extensions.some(item => item.path === "builtin:mcp"), true);

  settings.setPackages(["npm:missing-package"]);
  const skipped = await pm.resolve(async () => "skip");
  assert.deepEqual(skipped.installFailures, []);
  await assert.rejects(() => pm.resolve(async () => "error"), /Missing source: npm:missing-package/);
  const failed = await pm.resolve();
  assert.equal(failed.installFailures.some(item => item.source === "npm:missing-package"), true);
  await assert.rejects(() => pm.install("npm:missing-package"), /explicit host/);
});

test("resolveExtensionSources keeps local files and trims outer whitespace", async t => {
  const { cwd, agentDir } = await fixture(t);
  const pm = manager(cwd, agentDir, piSettings());
  await writeFile(join(cwd, "code.ts"), "");
  await writeFile(join(cwd, "test\u3000code.ts"), "");
  const trimmed = await pm.resolveExtensionSources(["  code.ts  "], { temporary: true });
  assert.deepEqual(trimmed.extensions.map(item => item.path), [join(cwd, "code.ts")]);
  const kept = await pm.resolveExtensionSources(["test\u3000code.ts"], { temporary: true });
  assert.deepEqual(kept.extensions.map(item => item.path), [join(cwd, "test\u3000code.ts")]);
  const listed = pm.listConfiguredPackages();
  assert.deepEqual(listed, []);
});

test("untrusted project settings stay unread and unwritable", async t => {
  const { cwd, agentDir } = await fixture(t);
  const settings = piSettings(false);
  settings.setPackages(["./user-pkg"]);
  const pm = manager(cwd, agentDir, settings);
  assert.throws(() => pm.addSourceToSettings("./project-pkg", { local: true }), /not trusted/);
  assert.deepEqual(pm.listConfiguredPackages().map(item => item.source), ["./user-pkg"]);
});
