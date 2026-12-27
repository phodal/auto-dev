import assert from "node:assert/strict";
import { access, mkdir, readFile, rm, stat, writeFile } from "node:fs/promises";
import { join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { buildInitialMessage } from "../coding-agent/js/cli-args.mjs";
import { processFileArguments } from "../coding-agent/js/file-arguments.mjs";
import { resolveReadPath } from "../coding-agent/js/path-utils.mjs";
import * as kotlin from "../coding-agent/build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

const compiled = typeof kotlin.jsProcessLoadedFileArguments === "function";

const TINY_PNG_BASE64 =
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==";
const workspaceRoot = fileURLToPath(new URL("../../build/", import.meta.url));

function tinyBmp() {
  const buffer = Buffer.alloc(58);
  buffer.write("BM", 0, "ascii");
  buffer.writeUInt32LE(buffer.length, 2);
  buffer.writeUInt32LE(54, 10);
  buffer.writeUInt32LE(40, 14);
  buffer.writeInt32LE(1, 18);
  buffer.writeInt32LE(1, 22);
  buffer.writeUInt16LE(1, 26);
  buffer.writeUInt16LE(24, 28);
  buffer.writeUInt32LE(0, 30);
  buffer.writeUInt32LE(4, 34);
  buffer[56] = 0xff;
  return buffer;
}

async function workspace(t) {
  const cwd = join(workspaceRoot, "file-arguments-" + process.pid + "-" + Math.random().toString(16).slice(2));
  await mkdir(cwd, { recursive: true });
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

function hostFor(cwd, overrides = {}) {
  return {
    cwd,
    resolveReadPath,
    resolve,
    async exists(path) {
      try {
        await access(path);
        return true;
      } catch {
        return false;
      }
    },
    stat,
    readFile,
    ...overrides,
  };
}

function parsed(messages = []) {
  return { messages: [...messages], fileArgs: [], unknownFlags: new Map(), resumeFlags: [], diagnostics: [] };
}

test("buildInitialMessage merges stdin, file text and the first CLI message", () => {
  const withStdin = parsed(["Summarize the text given"]);
  assert.equal(
    buildInitialMessage({ parsed: withStdin, stdinContent: "README contents\n" }).initialMessage,
    "README contents\nSummarize the text given",
  );
  assert.deepEqual(withStdin.messages, []);

  const stdinOnly = parsed();
  assert.equal(
    buildInitialMessage({ parsed: stdinOnly, stdinContent: "README contents" }).initialMessage,
    "README contents",
  );

  const combined = parsed(["Explain it", "Second message"]);
  const result = buildInitialMessage({ parsed: combined, stdinContent: "stdin\n", fileText: "file\n" });
  assert.equal(result.initialMessage, "stdin\nfile\nExplain it");
  assert.deepEqual(combined.messages, ["Second message"]);
});

test("file argument adapter fails closed until Kotlin is compiled", async () => {
  if (compiled) return;
  await assert.rejects(
    () => processFileArguments(["notes.txt"], { host: hostFor(".") }),
    /Compiled Kotlin file arguments are required/,
  );
});

test("processFileArguments always attaches images and still reads text", { skip: !compiled }, async t => {
  const cwd = await workspace(t);
  const imagePath = join(cwd, "test.png");
  const textPath = join(cwd, "test.txt");
  await writeFile(imagePath, Buffer.from(TINY_PNG_BASE64, "base64"));
  await writeFile(textPath, "Hello, world!");
  const options = { host: hostFor(cwd) };

  const image = await processFileArguments([imagePath], options);
  assert.equal(image.images.length, 1);
  assert.equal(image.images[0].type, "image");

  const text = await processFileArguments([textPath], options);
  assert.equal(text.images.length, 0);
  assert.match(text.text, /Hello, world!/);
});

test("processFileArguments converts BMP attachments to PNG", { skip: !compiled }, async t => {
  const cwd = await workspace(t);
  const imagePath = join(cwd, "test.bmp");
  await writeFile(imagePath, tinyBmp());
  const result = await processFileArguments([imagePath], { host: hostFor(cwd) });
  assert.equal(result.images.length, 1);
  assert.equal(result.images[0].mimeType, "image/png");
  assert.match(result.text, /\[Image converted from image\/bmp to image\/png.\]/);
});

test("missing files and absent host fail without exiting", { skip: !compiled }, async t => {
  const cwd = await workspace(t);
  const missing = join(cwd, "missing.txt");
  let exited = false;
  const original = process.exit;
  process.exit = () => {
    exited = true;
    throw new Error("process.exit");
  };
  try {
    await assert.rejects(() => processFileArguments([missing], { host: hostFor(cwd) }), /File not found/);
    await assert.rejects(() => processFileArguments(["notes.txt"], {}), /Host file access is required/);
  } finally {
    process.exit = original;
  }
  assert.equal(exited, false);
});

test("empty files are skipped and BOM is stripped", { skip: !compiled }, async t => {
  const cwd = await workspace(t);
  await writeFile(join(cwd, "empty.txt"), "");
  await writeFile(join(cwd, "bom.txt"), "\uFEFFTitle");
  const empty = await processFileArguments([join(cwd, "empty.txt")], { host: hostFor(cwd) });
  assert.equal(empty.text, "");
  assert.deepEqual(empty.images, []);
  const bom = await processFileArguments([join(cwd, "bom.txt")], { host: hostFor(cwd) });
  assert.match(bom.text, /<file name=".*bom\.txt">\nTitle\n<\/file>\n/);
});
