import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { spawnSync } from "node:child_process";
import {
  copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, symlinkSync, writeFileSync,
} from "node:fs";
import path from "node:path";
import { pathToFileURL } from "node:url";
import { build, command, log, prepare, reference, revision, root, types, checkReference } from "./reference.mjs";
import { schemaSuite, suites, supplementary } from "./suites.mjs";

const flags = new Set(process.argv.slice(2));
for (const flag of flags) assert(["--offline", "--no-build", "--prepare"].includes(flag), "Unknown option " + flag);
const library = root;
const bridge = name => path.join(library, "conformance", name);
const text = file => readFileSync(file, "utf8");
const sha = file => createHash("sha256").update(readFileSync(file)).digest("hex");
const packages = path.join(reference, "packages");
const typeTest = "agent-tool-typebox.test.ts";
const schemaTypeTest = "typebox-static.test.ts";

prepare(flags.has("--offline"));
if (flags.has("--prepare")) process.exit(0);
if (!flags.has("--no-build")) build(flags.has("--offline"));
const runDirectory = mkdtempSync(path.join(log, "run-"));

// Pi's find tests need fd. Expose just that binary if installed by Pi outside PATH.
function testPath() {
  const name = process.platform === "win32" ? "fd.exe" : "fd";
  if (process.env.PATH.split(path.delimiter).some(dir => existsSync(path.join(dir, name)))) return process.env.PATH;
  const installed = path.join(process.env.HOME ?? "", ".pi", "agent", "bin", name);
  assert(existsSync(installed), "Install fd and put it on PATH to run the Pi reference tests.");
  const bin = path.join(runDirectory, "bin");
  mkdirSync(bin);
  symlinkSync(installed, path.join(bin, name));
  return process.env.PATH + path.delimiter + bin;
}
const executablePath = testPath();

function validateInventory(folder, names) {
  const tests = readdirSync(folder).filter(file => file.endsWith(".test.ts"));
  assert.deepEqual(tests.sort(), names.sort(), "Review upstream coverage for " + folder);
}
validateInventory(path.join(packages, "agent/test"), [
  ...suites.agent.files.map(name => name + ".test.ts"), typeTest,
]);
validateInventory(path.join(packages, "schema/test"), [
  ...schemaSuite.files.map(name => name + ".test.ts"), schemaTypeTest,
]);
validateInventory(path.join(packages, "coding-agent/test/session-manager"),
  suites.sessions.files.filter(name => name.startsWith("session-manager/")).map(name => path.basename(name) + ".test.ts"));

function schemaTypeCheck() {
  const dir = path.join(runDirectory, "schema-typecheck");
  const originalDir = path.join(packages, "schema");
  const tests = ["test/" + schemaTypeTest, "test/builders.test.ts"];
  const hashes = {};
  for (const sub of ["src", "test"]) mkdirSync(path.join(dir, sub), { recursive: true });
  symlinkSync(path.join(reference, "node_modules"), path.join(dir, "node_modules"), "dir");
  symlinkSync(path.join(library, "schema/js"), path.join(dir, "sdk"), "dir");
  writeFileSync(path.join(dir, "src/index.ts"), 'export * from "../sdk/index.mjs";\n');
  for (const file of tests) {
    const original = path.join(originalDir, file);
    copyFileSync(original, path.join(dir, file));
    hashes[file] = sha(original);
    assert.equal(hashes[file], sha(path.join(dir, file)));
  }
  for (const cwd of [originalDir, dir]) {
    command(cwd, path.join(types, "node_modules/.bin/tsc"), [
      "--noEmit", "--strict", "--module", "preserve", "--customConditions", "source",
      "--ignoreConfig", "--target", "esnext", "--allowImportingTsExtensions", "--skipLibCheck", ...tests,
    ]);
  }
  return { hashes, passed: true };
}

// Type-only expectTypeOf tests need a real type checker. Use an unchanged copy with the public adapter's declarations.
function typeCheck() {
  const cwd = path.join(runDirectory, "typecheck");
  for (const subdir of ["src", "test"]) mkdirSync(path.join(cwd, subdir), {recursive: true});
  symlinkSync(path.join(reference, "node_modules"), path.join(cwd, "node_modules"), "dir");
  const original = path.join(packages, "agent/test", typeTest);
  copyFileSync(original, path.join(cwd, "test", typeTest));
  copyFileSync(path.join(library, "agent/js/types.d.ts"), path.join(cwd, "src/types.ts"));
  assert.equal(sha(original), sha(path.join(cwd, "test", typeTest)));
  command(cwd, path.join(types, "node_modules/.bin/tsc"), [
    "--noEmit", "--strict", "--module", "preserve", "--customConditions", "source",
    "--target", "esnext", "--allowImportingTsExtensions", "--skipLibCheck", "test/" + typeTest,
  ]);
  const clients = readdirSync(bridge("typecheck")).filter(file => file.endsWith("-client.ts")).sort();
  assert(clients.includes("agent-client.ts"));
  command(library, path.join(types, "node_modules/.bin/tsc"), [
    "--noEmit", "--strict", "--module", "preserve", "--target", "esnext",
    ...clients.map(file => "conformance/typecheck/" + file),
  ]);
  return { file: typeTest, sha256: sha(original), passed: true, clients, schema: schemaTypeCheck() };
}

function runVitest(label, dir, files, overrides) {
  const json = path.join(runDirectory, label + ".json");
  const home = path.join(runDirectory, label + "-home");
  mkdirSync(home);
  // No credentials, developer extensions, real home directory or ambient model configuration.
  const env = {
    PATH: executablePath, HOME: home, PI_OFFLINE: "1", TZ: "UTC", LANG: "en_US.UTF-8",
    ...overrides,
  };
  const invocation = spawnSync(path.join(reference, "node_modules/.bin/vitest"), [
    "run", ...files, "--config", bridge("vitest.config.mjs"),
    // The JSON reporter alone can omit unhandled rejections even on a failed exit.
    "--reporter=default", "--reporter=json", "--outputFile.json=" + json,
  ], {cwd: dir, encoding: "utf8", env, timeout: 300_000, maxBuffer: 8 * 1024 * 1024});
  const output = (invocation.stdout ?? "") + (invocation.stderr ?? "");
  writeFileSync(path.join(runDirectory, label + ".log"), output);
  if (invocation.error) throw invocation.error;
  if (!existsSync(json)) throw new Error(label + " produced no report\n" + output);
  const report = JSON.parse(text(json));
  for (const result of report.testResults) {
    if (result.status === "failed") console.error(result.name, result.message);
    for (const test of result.assertionResults) {
      if (test.status === "failed") console.error(test.fullName, test.failureMessages[0]?.slice(0, 600));
    }
  }
  assert.equal(invocation.status, 0, "Vitest failed. See " + path.join(runDirectory, label + ".log"));
  assert.equal(report.success, true, "Vitest reported an unsuccessful run. See " + json);
  assert.equal(report.numFailedTests, 0);
  assert.equal(report.numFailedTestSuites, 0);
  assert.deepEqual(report.testResults.map(result => path.relative(dir, result.name)).sort(), files.sort());
  const results = [];
  for (const file of report.testResults) {
    assert(file.assertionResults.length, "No cases in " + file.name);
    for (const test of file.assertionResults) {
      assert(["passed", "skipped"].includes(test.status));
      results.push([path.relative(dir, file.name), test.fullName, test.status]);
    }
  }
  assert.equal(results.length, report.numTotalTests);
  return results.sort((a, b) => JSON.stringify(a).localeCompare(JSON.stringify(b)));
}

// Direct comparisons and companion probes for the multiplatform commonTest suites.
// Verify a separately supplied checkout before using its source with the pinned dependencies.
function contracts() {
  const oracle = path.resolve(process.env.AUTODEV_PI_SOURCE ?? reference);
  const git = (...args) => command(oracle, "git", args, {stdio: "pipe"}).trim();
  assert.equal(git("rev-parse", "HEAD"), revision, "Unexpected Pi source revision");
  assert.equal(git("status", "--porcelain", "--", "packages/agent/src", "packages/agent/test"), "");
  const files = git("ls-files", "-z", "--", "packages/agent/src", "packages/agent/test").split("\0").filter(Boolean);
  assert(files.length > 0);
  const hashes = Object.fromEntries(files.map(file => [file, sha(path.join(oracle, file))]));
  for (const [file, hash] of Object.entries(hashes)) assert.equal(hash, sha(path.join(reference, file)), file);
  const tests = readdirSync(bridge("contracts")).filter(file => file.endsWith(".spec.mjs"))
    .map(file => "contracts/" + file);
  for (const name of ["agent-loop", "agent-state", "argument-values", "codex-websocket", "extension-dispatch", "extension-hooks", "extension-loader",
    "portable-loop", "provider-costs", "provider-retries", "proxy-frames", "proxy-lifecycle", "schema-dynamic",
    "state-enumeration", "tool-arguments-raw", "tool-batches", "tool-errors", "tool-hooks"]) {
    assert(tests.includes("contracts/" + name + ".spec.mjs"), "Missing contract " + name);
  }
  const results = runVitest("contracts", bridge("."), tests, {
    AUTODEV_REFERENCE: "1", AUTODEV_AGENT_ORACLE: path.join(oracle, "packages"),
  });
  assert(results.every(([, , status]) => status === "passed"), "A contract probe was skipped");
  const byFile = Object.fromEntries(tests.map(file => [file, results.filter(([name]) => name === file).length]));
  console.log("Additional checks", byFile);
  return { separateCheckout: oracle !== reference, hashes, byFile };
}

function run(name, suite, upstream) {
  const dir = path.join(packages, suite.package);
  const label = name + (upstream ? "-reference" : "-kotlin");
  const trace = path.join(runDirectory, label + ".ndjson");
  const env = {AUTODEV_REFERENCE: upstream ? "1" : "0", AUTODEV_SUITE: name, AUTODEV_TRACE: trace};
  if (suite.children && !upstream) env.NODE_OPTIONS = "--import=" + pathToFileURL(bridge("node-resolver.mjs")).href;
  const files = suite.files.map(name => "test/" + name + ".test.ts");
  // Some tools construct their workspace from cwd but create fixtures in os.tmpdir().
  // Keep those files inside the same grant on both sides, including during shell tests.
  let temp;
  if (suite.workspaceTemp) {
    const parent = path.join(dir, "node_modules");
    mkdirSync(parent, { recursive: true });
    temp = mkdtempSync(path.join(parent, ".autodev-tools-"));
    env.TMPDIR = env.TMP = env.TEMP = temp;
  }
  let results;
  try {
    results = runVitest(label, dir, files, env);
  } finally {
    if (temp) rmSync(temp, { recursive: true, force: true });
  }
  if (!upstream) {
    const events = text(trace).trim().split("\n").map(line => JSON.parse(line));
    for (const target of suite.modules) {
      assert(events.some(event => event.module === target), "Missing KMP redirection for " + target);
    }
    const compiled = "autodev3-" + suite.package + ".mjs";
    assert(events.some(event => event.kotlin === compiled), "No compiled library loaded for " + compiled);
    for (const file of suite.children ?? []) {
      const module = { "edit-diff.ts": "edit-diff.mjs", "read.ts": "files.mjs" }[file];
      assert(module, "Unknown child module " + file);
      const source = pathToFileURL(path.join(packages, "coding-agent/src/core/tools", file)).href;
      const expected = pathToFileURL(path.join(library, "coding-agent/js", module)).href;
      assert(events.some(event => event.id === source && event.url === expected),
        "Child process missed Kotlin implementation for " + file);
    }
  }
  return results;
}

const summary = {revision, typeCheck: typeCheck(), contracts: contracts(),
  schema: { suites: {}, passed: 0, skipped: [] },
  suites: {}, coverage: {}, passed: 0, skipped: [], supplementary: { suites: {}, passed: 0, skipped: [] }};
const selected = new Set();
function compare(name, suite, target) {
  const inventory = summary.coverage[suite.package] ??= {
    upstreamTestFiles: readdirSync(path.join(packages, suite.package, "test"), {recursive: true})
      .filter(file => file.endsWith(".test.ts")).length,
    runtimeFiles: 0, typeFiles: ["agent", "schema"].includes(suite.package) ? 1 : 0,
  };
  for (const file of suite.files) {
    const key = suite.package + "/test/" + file + ".test.ts";
    assert(!selected.has(key), "Duplicate coverage for " + key);
    selected.add(key);
    if (target !== summary.supplementary) inventory.runtimeFiles++;
    else inventory.supplementaryFiles = (inventory.supplementaryFiles ?? 0) + 1;
  }
  const expected = run(name, suite, true);
  const results = run(name, suite, false);
  assert.deepEqual(results, expected, "Changed case list, outcome or skip status for " + name);
  const hashes = Object.fromEntries(suite.files.map(file => {
    const test = path.join(suite.package, "test", file + ".test.ts");
    return [test, sha(path.join(packages, test))];
  }));
  const passed = results.filter(([, , status]) => status === "passed").length;
  const byFile = Object.fromEntries(Object.keys(hashes).map(key => [key, { passed: 0, skipped: 0 }]));
  for (const [file, , status] of results) byFile[suite.package + "/" + file][status]++;
  target.suites[name] = { passed, skipped: results.length - passed, hashes, byFile };
  target.passed += passed;
  for (const [file, title, status] of results) {
    if (status === "skipped") target.skipped.push({ file: suite.package + "/" + file, title });
  }
  console.log(name, passed + " passed,", results.length - passed + " skipped");
}
compare("schema", schemaSuite, summary.schema);
// These two TypeBox conversions have no JSON representation and are skipped upstream.
assert.deepEqual(summary.schema.skipped, [
  "Value.Convert.Any Should Convert 8", "Value.Convert.Null Should Convert 18",
].map(title => ({ file: "schema/test/coerce-typebox.test.ts", title })));
for (const [name, suite] of Object.entries(suites)) compare(name, suite, summary);
for (const [name, suite] of Object.entries(supplementary)) compare(name, suite, summary.supplementary);
const resourceSkips = process.platform === "win32" ? [
  "creates new auth files with owner-only permissions", "preserves the mode of an existing auth file",
].map(name => ({ file: "coding-agent/test/auth-storage.test.ts", title: "AuthStorage " + name })) : [{
  file: "coding-agent/test/resource-loader.test.ts",
  title: "DefaultResourceLoader loadProjectContextFiles - same file through different paths " +
    "should load the global context once when the agent dir differs from disk only in casing",
}];
const retentionSkips = [
  "Anthropic Provider should use 1h cache TTL when PI_CACHE_RETENTION=long",
  "Anthropic Provider should use default cache TTL (no ttl field) when PI_CACHE_RETENTION is not set",
  "OpenAI Responses Provider should not set prompt_cache_retention when PI_CACHE_RETENTION is not set",
  "OpenAI Responses Provider should set prompt_cache_retention to 24h when PI_CACHE_RETENTION=long",
].map(name => ({ file: "ai/test/cache-retention.test.ts", title: "Cache Retention (PI_CACHE_RETENTION) " + name }));
assert.deepEqual(summary.supplementary.skipped, [...resourceSkips, ...retentionSkips]);
// Live-provider checks remain visible, and an accidental new skip must fail conformance.
const liveChecks = [
  "LLM summarization should generate a compaction result for the large session",
  "LLM summarization should produce valid session after compaction",
].map(title => ({file: "coding-agent/test/compaction.test.ts", title}));
const inactivePlatform = process.platform === "win32"
  ? "POSIX backslash still escapes glob characters" : "Windows backslash patterns match like forward-slash patterns";
const windowsOnly = process.platform === "win32" ? [] : [{
  file: "coding-agent/test/paths.test.ts",
  title: "normalizeWindowsShellPath is applied by normal path handling on Windows",
}];
assert.deepEqual(summary.skipped, [...liveChecks, ...windowsOnly, {
  file: "coding-agent/test/suite/regressions/3302-find-path-glob.test.ts",
  title: "issue #3302 find returns no results for path-based glob patterns " + inactivePlatform,
}]);
checkReference();
const output = path.join(runDirectory, "summary.json");
writeFileSync(output, JSON.stringify(summary, null, 2) + "\n");
console.log(summary.passed + " runtime cases passed, " + summary.skipped.length + " skipped, agent type check passed");
console.log(summary.schema.passed + " schema cases passed (including upstream expected failures), " +
  summary.schema.skipped.length + " skipped, schema type checks passed");
console.log(summary.supplementary.passed + " supplementary passed, " + summary.supplementary.skipped.length + " skipped");
console.log(output);
