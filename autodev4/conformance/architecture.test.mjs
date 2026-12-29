import assert from "node:assert/strict";
import { execFileSync } from "node:child_process";
import { readFileSync, existsSync } from "node:fs";
import { fileURLToPath } from "node:url";
import path from "node:path";
import { test } from "node:test";

const runtime = fileURLToPath(new URL("../", import.meta.url));
const root = path.dirname(runtime.slice(0, -1));
const read = file => readFileSync(path.join(root, file), "utf8");
const graph = {
  schema: [], ai: [], agent: ["ai", "schema"], "coding-agent": ["agent"],
  codemode: ["coding-agent"], durable: [], "storage-sqlite": ["durable"],
  "storage-postgres": ["durable"], host: ["coding-agent", "codemode", "durable", "storage-sqlite"],
  gateway: ["durable", "host"], worker: ["host"], cli: ["host"],
};
const build = name => read(`autodev4/${name}/build.gradle.kts`);

test("the repository has one Runtime build and forwarding root launchers", () => {
  assert.match(read("gradlew"), /exec .*autodev4\/gradlew.*--project-dir/);
  assert.match(read("gradlew.bat"), /call .*autodev4\\gradlew.bat.*--project-dir/);
  for (const file of ["build.gradle.kts", "settings.gradle.kts", "gradle/libs.versions.toml", "gradle/wrapper/gradle-wrapper.jar"]) {
    assert.equal(existsSync(path.join(root, file)), false, file);
  }
  const settings = read("autodev4/settings.gradle.kts");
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
  const config = read("autodev4/build.gradle.kts");
  for (const target of ["jvm", "iosArm64", "iosSimulatorArm64", "js", "wasmJs"]) {
    assert.match(config, new RegExp(`\\b${target}\\s*[({]`));
  }
  assert.match(config, /KotlinMultiplatformAndroidLibraryTarget/);
  for (const module of ["cli", "storage-sqlite", "storage-postgres", "gateway", "worker"]) {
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
  for (const file of tracked) {
    assert(!/^(?:mpp-[^/]+|xiuper-[^/]+|commonMain|example|examples|prompts|\.idea|\.run|\.augment)\//.test(file), file);
    if (!existsSync(path.join(root, file))) continue;
    if (file.startsWith("autodev4/") && /\.(?:kt|kts)$/.test(file)) {
      assert.doesNotMatch(read(file), /^\s*import\s+(?:com\.intellij|org\.jetbrains\.jewel|cc\.unitmesh\.(?:devins|devti))\b/m, file);
    }
    if (file.startsWith(".github/") && /\.ya?ml$/.test(file)) {
      assert.doesNotMatch(read(file), /mpp-|xiuper-|buildPlugin|publishPlugin|compose-\*/, file);
    }
  }
});
