import assert from "node:assert/strict";
import { test } from "node:test";
import { ConfigValues } from "../coding-agent/js/config-values.mjs";

function values(host) {
  return new ConfigValues(host);
}

test("compiled Kotlin resolves literals, templates, and escapes from host.environment", () => {
  const env = { TEST_CONFIG_LEFT: "left", TEST_CONFIG_RIGHT: "right" };
  const resolver = values({ environment: name => env[name] });
  assert.equal(resolver.allowsCommands, false);
  assert.equal(resolver.resolveConfigValue("literal-key"), "literal-key");
  assert.equal(resolver.resolveConfigValue("$TEST_CONFIG_LEFT"), "left");
  assert.equal(resolver.resolveConfigValue("${TEST_CONFIG_LEFT}_$TEST_CONFIG_RIGHT"), "left_right");
  assert.equal(resolver.resolveConfigValue("$$TEST_CONFIG_LEFT"), "$TEST_CONFIG_LEFT");
  assert.equal(resolver.resolveConfigValue("$!literal-$TEST_CONFIG_RIGHT"), "!literal-right");
  assert.equal(resolver.getConfigValueEnvVarName("$TEST_CONFIG_LEFT"), "TEST_CONFIG_LEFT");
  assert.deepEqual(resolver.getConfigValueEnvVarNames("${TEST_CONFIG_LEFT}_$TEST_CONFIG_RIGHT"), [
    "TEST_CONFIG_LEFT",
    "TEST_CONFIG_RIGHT",
  ]);
});

test("scoped env wins, empty scoped values fall through, and missing names stay unresolved", () => {
  const resolver = values({ environment: name => (name === "TEST_CONFIG_SCOPED" ? "process" : undefined) });
  assert.equal(resolver.resolveConfigValue("$TEST_CONFIG_SCOPED", { TEST_CONFIG_SCOPED: "credential" }), "credential");
  assert.equal(resolver.resolveConfigValue("$TEST_CONFIG_SCOPED", { TEST_CONFIG_SCOPED: "" }), "process");
  assert.equal(resolver.resolveConfigValue("$TEST_CONFIG_SCOPED"), "process");
  assert.equal(resolver.resolveConfigValue("$MISSING_CONFIG_VALUE"), undefined);
  assert.deepEqual(resolver.getMissingConfigValueEnvVarNames("$MISSING_CONFIG_VALUE"), ["MISSING_CONFIG_VALUE"]);
  assert.equal(resolver.isConfigValueConfigured("$TEST_CONFIG_SCOPED"), true);
  assert.equal(resolver.isConfigValueConfigured("$MISSING_CONFIG_VALUE"), false);
});

test("commands require explicit host.execute and Kotlin trims stdout", () => {
  const seen = [];
  const resolver = values({
    execute(command) {
      seen.push(command);
      if (command === "echo '  spaced-key  '") return "  spaced-key  \n";
      if (command === "printf 'line1\\nline2'") return "line1\nline2\n";
      if (command === "fail") throw new Error("command failed");
      if (command === "empty") return "  \n";
      return undefined;
    },
  });
  assert.equal(resolver.allowsCommands, true);
  assert.equal(resolver.isCommandConfigValue("!echo '  spaced-key  '"), true);
  assert.equal(resolver.resolveConfigValue("!echo '  spaced-key  '"), "spaced-key");
  assert.equal(resolver.resolveConfigValue("!printf 'line1\\nline2'"), "line1\nline2");
  assert.equal(resolver.resolveConfigValue("!fail"), undefined);
  assert.equal(resolver.resolveConfigValue("!empty"), undefined);
  assert.equal(resolver.resolveConfigValue("!missing"), undefined);
  assert.deepEqual(seen, ["echo '  spaced-key  '", "printf 'line1\\nline2'", "fail", "empty", "missing"]);
});

test("without execute, command values stay unresolved and errors redact the command", () => {
  const resolver = values();
  assert.equal(resolver.allowsCommands, false);
  assert.equal(resolver.resolveConfigValue("!echo key"), undefined);
  assert.throws(
    () => resolver.resolveConfigValueOrThrow("!echo key", "API key"),
    error => error.message === "Failed to resolve API key from shell command",
  );
});

test("success and failure caches stay on the shared instance until cleared", () => {
  let runs = 0;
  const host = {
    execute(command) {
      runs += 1;
      return command === "fail" ? undefined : `value-${runs}`;
    },
  };
  const resolver = values(host);
  const other = values(host);
  assert.equal(resolver.resolveConfigValue("!ok"), "value-1");
  assert.equal(resolver.resolveConfigValue("!ok"), "value-1");
  assert.equal(runs, 1);
  assert.equal(other.resolveConfigValue("!ok"), "value-2");
  resolver.clearConfigValueCache();
  assert.equal(resolver.resolveConfigValue("!ok"), "value-3");
  assert.equal(resolver.resolveConfigValue("!fail"), undefined);
  assert.equal(resolver.resolveConfigValue("!fail"), undefined);
  resolver.clearConfigValueCacheEntry("!fail");
  assert.equal(resolver.resolveConfigValue("!fail"), undefined);
  assert.equal(runs, 5);
});

test("uncached resolution and headers use the same Kotlin resolver", () => {
  let runs = 0;
  const resolver = values({
    environment: name => (name === "TOKEN" ? "secret" : undefined),
    execute() {
      runs += 1;
      return "  hdr  ";
    },
  });
  assert.equal(resolver.resolveConfigValueUncached("!cmd"), "hdr");
  assert.equal(resolver.resolveConfigValueUncached("!cmd"), "hdr");
  assert.equal(runs, 2);
  assert.equal(resolver.resolveConfigValueOrThrow("$TOKEN", "API key"), "secret");
  assert.throws(
    () => resolver.resolveConfigValueOrThrow("$ABSENT", "API key"),
    /Failed to resolve API key from environment variable: ABSENT/,
  );
  assert.deepEqual(resolver.resolveHeaders({ "X-Token": "$TOKEN", "X-Cmd": "!cmd", "X-Skip": "$ABSENT" }), {
    "X-Token": "secret",
    "X-Cmd": "hdr",
  });
  assert.equal(runs, 3);
  assert.equal(resolver.resolveHeaders({ "X-Skip": "$ABSENT" }), undefined);
  assert.throws(
    () => resolver.resolveHeadersOrThrow({ "X-Skip": "$ABSENT" }, 'provider "demo"'),
    /Failed to resolve provider "demo" header "X-Skip" from environment variable: ABSENT/,
  );
});
