import assert from "node:assert/strict";
import { mkdtemp, readdir, readFile, rm, stat } from "node:fs/promises";
import { tmpdir } from "node:os";
import { basename, join } from "node:path";
import { test } from "node:test";
import { createBashTool as portableBash } from "../coding-agent/js/process.mjs";
import { SessionManager } from "../coding-agent/js/session.mjs";
import {
  createAgentSession, createAllToolDefinitions, createBashTool,
} from "../coding-agent/js/trusted-local.mjs";

const outputSchema = {
  type: "object",
  required: ["output", "truncated", "exit_code", "wall_time_seconds"],
  properties: {
    output: { type: "string", description: "Combined stdout and stderr, possibly truncated" },
    truncated: { type: "boolean" },
    full_output_path: { type: "string", description: "Full output, when truncated" },
    full_output_error: {
      type: "string",
      description: "Why the full output could not be saved, when truncated and saving failed",
    },
    exit_code: { type: "number" },
    wall_time_seconds: { type: "number" },
  },
};

async function workspace(t) {
  const cwd = await mkdtemp(join(tmpdir(), "autodev3-sdk-bash-output-"));
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

async function forget(t, result) {
  const path = result?.structuredContent?.full_output_path ?? result?.details?.fullOutputPath;
  if (path) t.after(() => rm(path, { force: true }));
}

const posix = { skip: process.platform === "win32", timeout: 15000 };

test("portable bash still refuses a local shell and does not invent a result", async t => {
  const cwd = await workspace(t);
  const tool = portableBash(cwd);
  await assert.rejects(tool.execute("denied", { command: "echo out; exit 3" }), /trustedShell/);
  assert.deepEqual(tool.outputSchema, outputSchema);
});

test("trusted bash declares the Pi output schema and keeps structured non-zero exits", posix, async t => {
  const cwd = await workspace(t);
  const definitions = createAllToolDefinitions(cwd);
  const tool = createBashTool(cwd);
  const failed = await tool.execute("nonzero", { command: "echo out; exit 3" });
  assert.equal(failed.isError, true);
  assert.equal(failed.content[0].text, "out\n\n\nCommand exited with code 3");
  assert.equal(failed.structuredContent.output, "out\n");
  assert.equal(failed.structuredContent.truncated, false);
  assert.equal(failed.structuredContent.exit_code, 3);
  assert.equal(typeof failed.structuredContent.wall_time_seconds, "number");
  assert.equal("full_output_path" in failed.structuredContent, false);
  assert.deepEqual(definitions.bash.outputSchema, outputSchema);
  assert.deepEqual(tool.outputSchema, outputSchema);

  const ok = await tool.execute("ok", { command: "echo fine" });
  assert.equal(ok.isError, undefined);
  assert.equal(ok.structuredContent.output, "fine\n");
  assert.equal(ok.structuredContent.exit_code, 0);

  const empty = await tool.execute("empty", { command: "true" });
  assert.equal(empty.content[0].text, "(no output)");
  assert.deepEqual(
    { output: empty.structuredContent.output, truncated: empty.structuredContent.truncated },
    { output: "", truncated: false },
  );
});

test("injected runner returns structured content without opening a local shell", async t => {
  const cwd = await workspace(t);
  let ran = 0;
  const tool = portableBash(cwd, {
    operations: {
      async exec(command, dir, { onData }) {
        ran++;
        assert.equal(dir, cwd);
        onData(Buffer.from(command === "fail" ? "injected\n" : "ok\n"));
        return { exitCode: command === "fail" ? 4 : 0 };
      },
    },
  });
  const failed = await tool.execute("inject-fail", { command: "fail" });
  assert.equal(ran, 1);
  assert.equal(failed.isError, true);
  assert.equal(failed.structuredContent.output, "injected\n");
  assert.equal(failed.structuredContent.exit_code, 4);
  const ok = await tool.execute("inject-ok", { command: "ok" });
  assert.equal(ran, 2);
  assert.equal(ok.structuredContent.exit_code, 0);
  assert.deepEqual(tool.outputSchema, outputSchema);
  await assert.rejects(portableBash(cwd).execute("still-denied", { command: "true" }), /trustedShell/);
});

test("structured output stays complete past the model line cap and keeps a full log", posix, async t => {
  const cwd = await workspace(t);
  const result = await createBashTool(cwd).execute("medium", { command: "seq 1 3000" });
  await forget(t, result);
  assert.equal(result.details.truncation.truncated, true);
  assert.equal(result.structuredContent.truncated, false);
  assert.equal(result.structuredContent.output, `${Array.from({ length: 3000 }, (_, i) => i + 1).join("\n")}\n`);
  assert.equal("full_output_path" in result.structuredContent, false);
  assert.equal(typeof result.details.fullOutputPath, "string");
  assert.match(basename(result.details.fullOutputPath), /^autodev3-bash-[0-9a-f-]{36}\.log$/);
  assert.match(result.content[0].text, /\[Showing lines \d+-\d+ of \d+\. Full output: /);
  const full = await readFile(result.details.fullOutputPath, "utf8");
  assert.equal(full.startsWith("1\n2\n3\n"), true);
  assert.equal(full.endsWith("2998\n2999\n3000\n"), true);
  if (process.platform !== "win32") assert.equal((await stat(result.details.fullOutputPath)).mode & 0o077, 0);
});

test("structured output truncates at 1 MiB and points at the complete log", posix, async t => {
  const cwd = await workspace(t);
  const result = await createBashTool(cwd).execute("large", { command: "seq 1 300000" });
  await forget(t, result);
  const structured = result.structuredContent;
  assert.equal(structured.truncated, true);
  assert.equal(structured.output.startsWith("1\n2\n3\n"), true);
  assert.equal(structured.output.endsWith("299999\n300000\n"), true);
  assert.match(structured.output, /\n\n\[\.\.\. \d+ bytes omitted \.\.\.\]\n\n/);
  assert.ok(Buffer.byteLength(structured.output) < 1024 * 1024 + 100);
  assert.equal(structured.full_output_path, result.details.fullOutputPath);
  const full = await readFile(structured.full_output_path, "utf8");
  assert.equal(full.endsWith("300000\n"), true);
});

test("custom runner spills a private full log without opening a local shell", async t => {
  const cwd = await workspace(t);
  const tool = portableBash(cwd, {
    operations: {
      async exec(_command, dir, { onData }) {
        assert.equal(dir, cwd);
        for (let i = 1; i <= 3000; i++) onData(Buffer.from(`${i}\n`));
        return { exitCode: 0 };
      },
    },
  });
  const result = await tool.execute("inject-lines", { command: "seq" });
  await forget(t, result);
  assert.equal(result.details.truncation.truncated, true);
  assert.equal(result.structuredContent.truncated, false);
  assert.equal(typeof result.details.fullOutputPath, "string");
  assert.equal(await readFile(result.details.fullOutputPath, "utf8"), `${Array.from({ length: 3000 }, (_, i) => i + 1).join("\n")}\n`);
  if (process.platform !== "win32") assert.equal((await stat(result.details.fullOutputPath)).mode & 0o077, 0);
  await assert.rejects(portableBash(cwd).execute("still-denied", { command: "true" }), /trustedShell/);
});

test("aborted truncated bash removes the partial private log", async t => {
  const cwd = await workspace(t);
  // Other Node test workers may be spilling their own output in the system temp directory.
  for (const key of process.platform === "win32" ? ["TEMP", "TMP"] : ["TMPDIR"]) {
    const previous = process.env[key];
    process.env[key] = cwd;
    t.after(() => {
      if (previous === undefined) delete process.env[key];
      else process.env[key] = previous;
    });
  }
  const ready = Promise.withResolvers();
  const controller = new AbortController();
  const tool = portableBash(cwd, {
    operations: {
      async exec(_command, _dir, { onData, signal }) {
        for (let i = 1; i <= 3000; i++) onData(Buffer.from(`${i}\n`));
        ready.resolve();
        await new Promise((_, reject) => {
          const fail = () => reject(new Error("aborted"));
          if (signal.aborted) fail();
          else signal.addEventListener("abort", fail, { once: true });
        });
      },
    },
  });
  const pending = tool.execute("abort-log", { command: "chatty" }, controller.signal);
  await Promise.race([ready.promise, pending]);
  const files = await readdir(cwd);
  controller.abort();
  await assert.rejects(pending);
  assert.equal(files.length, 1);
  assert.match(files[0], /^autodev3-bash-.*\.log$/);
  assert.deepEqual(await readdir(cwd), []);
});

test("session bash keeps the output schema and still executes through the trusted tool", posix, async t => {
  const cwd = await workspace(t);
  const { session } = await createAgentSession({
    cwd, agentDir: cwd, sessionManager: SessionManager.inMemory(cwd),
  });
  t.after(() => session.dispose());
  const definition = session.getToolDefinition("bash");
  const bash = session.agent.state.tools.find(tool => tool.name === "bash");
  const result = await bash.execute("session-nonzero", { command: "echo out; exit 3" });
  assert.equal(result.isError, true);
  assert.equal(result.structuredContent.output, "out\n");
  assert.equal(result.structuredContent.exit_code, 3);
  assert.equal(typeof result.structuredContent.wall_time_seconds, "number");
  assert.deepEqual(definition.outputSchema, outputSchema);
});
