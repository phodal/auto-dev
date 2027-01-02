import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { readFileSync, existsSync } from "node:fs";
import { fileURLToPath } from "node:url";
import path from "node:path";
import { test } from "node:test";

const root = fileURLToPath(new URL("../", import.meta.url));
const read = file => readFileSync(path.join(root, file), "utf8");
const graph = {
  schema: [], ai: [], agent: ["ai", "schema"], "coding-agent": ["agent"],
  codemode: ["coding-agent"], "context-engine": [], durable: [], "storage-sqlite": ["durable"],
  "storage-postgres": ["durable"], host: ["coding-agent", "codemode", "context-engine", "durable", "storage-sqlite"],
  gateway: ["durable", "host"], worker: ["host", "storage-sqlite"], cli: ["host", "gateway"],
  platform: ["gateway", "host", "durable", "storage-sqlite"], "js-sdk": ["host"],
};
const build = name => read(`${name}/build.gradle.kts`);

test("the repository has one Runtime build and native Gradle launchers at its root", () => {
  assert(read("gradlew").includes('$APP_HOME/gradle/wrapper/gradle-wrapper.jar'));
  assert(read("gradlew.bat").includes(String.raw`%APP_HOME%\gradle\wrapper\gradle-wrapper.jar`));
  assert.equal(existsSync(path.join(root, "autodev4/settings.gradle.kts")), false);
  for (const file of ["build.gradle.kts", "settings.gradle.kts", "gradle/libs.versions.toml", "gradle/wrapper/gradle-wrapper.jar"]) {
    assert.equal(existsSync(path.join(root, file)), true, file);
  }
  const settings = read("settings.gradle.kts");
  assert.match(settings, /rootProject.name = "autodev4"/);
  const includes = [...settings.matchAll(/include\(([^)]+)\)/g)]
    .flatMap(match => [...match[1].matchAll(/"([^"]+)"/g)].map(value => value[1]));
  assert.deepEqual(includes.sort(), Object.keys(graph).sort());
  assert.doesNotMatch(settings, /includeBuild/);
});

test("module dependencies follow the documented acyclic graph", () => {
  for (const [module, expected] of Object.entries(graph)) {
    const dependencies = [...build(module).matchAll(/(?:api|implementation)\(project\(":([^"]+)"\)\)/g)]
      .map(match => match[1]);
    assert.deepEqual(dependencies.sort(), [...expected].sort(), module);
  }
  const visit = (module, parents = []) => {
    assert(!parents.includes(module), [...parents, module].join(" -> "));
    for (const dependency of graph[module]) visit(dependency, [...parents, module]);
  };
  Object.keys(graph).forEach(module => visit(module));
  assert.match(build("host"), /sourceSets\.jvmMain\.get\(\)\.dependencies\s*\{\s*api\(project\(":storage-sqlite"\)\)/);
});

test("KMP targets and IDE dependency rejection remain configured", () => {
  const config = read("build.gradle.kts");
  for (const target of ["jvm", "iosArm64", "iosSimulatorArm64", "js", "wasmJs"]) {
    assert.match(config, new RegExp(`\\b${target}\\s*[({]`));
  }
  assert.match(config, /KotlinMultiplatformAndroidLibraryTarget/);
  for (const module of ["cli", "storage-sqlite", "storage-postgres", "gateway", "worker", "platform"]) {
    assert(config.includes(`name == "${module}"`), module);
  }
  for (const group of ["com.intellij", "org.jetbrains.idea", "org.jetbrains.jewel"]) assert(config.includes(`"${group}"`));
  assert.match(config, /resolutionStrategy\.eachDependency/);
  for (const module of Object.keys(graph)) {
    if (module !== "cli") assert.doesNotMatch(build(module), /libs\.acp\./, module);
  }
  assert.match(build("cli"), /implementation\(libs\.acp\.sdk\)/);
});

test("tracked Runtime sources and automation have no legacy product dependencies", () => {
  const tracked = execFileSync("git", ["ls-files", "-z"], { cwd: root, encoding: "utf8" }).split("\0").filter(Boolean);
  assert.deepEqual(tracked.filter(file => /(^|\/)settings\.gradle(?:\.kts)?$/.test(file)), ["settings.gradle.kts"]);
  for (const file of tracked) {
    assert(!/^(?:mpp-[^/]+|xiuper-[^/]+|commonMain|example|autodev4|prompts|\.idea|\.run|\.augment)\//.test(file), file);
    if (!existsSync(path.join(root, file))) continue;
    if (/\.(?:kt|kts)$/.test(file)) {
      assert.doesNotMatch(read(file), /^\s*import\s+(?:com\.intellij|org\.jetbrains\.jewel|cc\.unitmesh\.(?:devins|devti))\b/m, file);
    }
    if (file.startsWith(".github/") && /\.ya?ml$/.test(file)) {
      assert.doesNotMatch(read(file), /mpp-|xiuper-|buildPlugin|publishPlugin|compose-\*/, file);
    }
  }
});

test("root documentation stays focused and relative markdown links resolve", () => {
  const allowedRootMarkdown = new Set([
    "README.md", "README.en.md", "NOTICE.md", "CHANGELOG.md", "AGENTS.md", "AGENTS.md.example",
  ]);
  const tracked = execFileSync("git", ["ls-files", "-z"], { cwd: root, encoding: "utf8" }).split("\0").filter(Boolean);
  const rootMarkdown = tracked.filter(file => !file.includes("/") && /\.md(?:\.example)?$/.test(file));
  assert.deepEqual(rootMarkdown.sort(), [...allowedRootMarkdown].sort());
  for (const file of [
    "docs/README.md", "docs/usage.md", "docs/usage.en.md", "docs/ARCHITECTURE.md", "docs/CHECKS.md",
    "docs/CODEMODE.md", "docs/CONFORMANCE.md", "docs/DURABLE-GUARANTEES.md", "docs/GRADLE-PARALLEL.md",
    "docs/IDE-INDEPENDENCE.md", "docs/PLUGINS.md", "docs/RESTRUCTURE-VALIDATION.md",
    "docs/PLATFORM.md", "docs/CLOUD-RUNTIME.md",
  ]) {
    assert.equal(existsSync(path.join(root, file)), true, file);
  }
  assert.equal(existsSync(path.join(root, "README.zh-CN.md")), false);

  const markdownFiles = tracked.filter(file => file.endsWith(".md") || file.endsWith(".md.example"));
  const linkPattern = /!?\[[^\]]*]\(([^)]+)\)/g;
  for (const file of markdownFiles) {
    if (!existsSync(path.join(root, file))) continue;
    const text = read(file);
    for (const match of text.matchAll(linkPattern)) {
      const href = match[1].trim().replace(/^<|>$/g, "");
      if (!href || href.startsWith("#") || href.startsWith("//") || /^[a-z][a-z0-9+.-]*:/i.test(href)) continue;
      const target = decodeURIComponent(href.split("#")[0].split("?")[0]);
      if (!target) continue;
      const resolved = path.resolve(path.dirname(path.join(root, file)), target);
      assert.equal(existsSync(resolved), true, `${file} -> ${href}`);
    }
  }
});
