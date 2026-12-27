import assert from "node:assert/strict";
import { mkdir, open, rm, writeFile } from "node:fs/promises";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { createReadTool } from "../coding-agent/js/files.mjs";

const IMAGE_READ_MAX_BYTES = 16 * 1024 * 1024;

const TINY_PNG_BASE64 =
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==";
const TINY_PNG = Buffer.from(TINY_PNG_BASE64, "base64");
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
  const cwd = join(workspaceRoot, "read-media-" + process.pid + "-" + Math.random().toString(16).slice(2));
  await mkdir(cwd, { recursive: true });
  t.after(() => rm(cwd, { recursive: true, force: true }));
  return cwd;
}

async function sparseFile(path, prefix, size) {
  const handle = await open(path, "w");
  try {
    if (prefix?.length) await handle.write(prefix, 0, prefix.length, 0);
    await handle.truncate(size);
  } finally {
    await handle.close();
  }
}

function textOf(result) {
  return (result.content ?? []).filter(block => block.type === "text").map(block => block.text).join("\n");
}

test("read keeps text structuredContent and the union output schema", async t => {
  const cwd = await workspace(t);
  await writeFile(join(cwd, "notes.txt"), "hello");
  const tool = createReadTool(cwd);
  assert.deepEqual(tool.outputSchema.anyOf[0], { type: "string" });
  assert.equal(tool.outputSchema.anyOf[1].properties.type.const, "image");
  const result = await tool.execute("text", { path: "notes.txt" });
  assert.equal(textOf(result), "hello");
  assert.equal(result.structuredContent, "hello");
  assert.equal(result.content.some(block => block.type === "image"), false);
});

test("read returns an image block from magic bytes and keeps fake png files as text", async t => {
  const cwd = await workspace(t);
  await writeFile(join(cwd, "image.txt"), TINY_PNG);
  await writeFile(join(cwd, "pixel.png"), TINY_PNG);
  await writeFile(join(cwd, "not-an-image.png"), "definitely not a png");
  const tool = createReadTool(cwd);
  const named = await tool.execute("magic", { path: "image.txt" });
  const image = named.content.find(block => block.type === "image");
  assert.equal(textOf(named), "Read image file image.txt [image/png]");
  assert.equal(image.mimeType, "image/png");
  assert.equal(image.data, TINY_PNG_BASE64);
  assert.deepEqual(named.structuredContent, {
    type: "image", data: image.data, mimeType: "image/png", note: textOf(named),
  });
  const pixel = await tool.execute("pixel", { path: "pixel.png" });
  assert.equal(pixel.structuredContent.note, "Read image file pixel.png [image/png]");
  const fake = await tool.execute("fake", { path: "not-an-image.png" });
  assert.equal(textOf(fake), "definitely not a png");
  assert.equal(fake.content.some(block => block.type === "image"), false);
  assert.equal(fake.structuredContent, "definitely not a png");
});

test("read converts a BMP attachment and still truncates oversized text", async t => {
  const cwd = await workspace(t);
  await writeFile(join(cwd, "image.bmp"), tinyBmp());
  await writeFile(join(cwd, "large-bytes.txt"), Array.from({ length: 500 }, (_, i) => `Line ${i + 1}: ${"x".repeat(200)}`).join("\n"));
  const tool = createReadTool(cwd);
  const bmp = await tool.execute("bmp", { path: "image.bmp" });
  const image = bmp.content.find(block => block.type === "image");
  assert.match(textOf(bmp), /Read image file image\.bmp \[image\/png\]/);
  assert.match(textOf(bmp), /\[Image converted from image\/bmp to image\/png\.\]/);
  assert.equal(image.mimeType, "image/png");
  assert.equal(Buffer.from(image.data, "base64")[0], 0x89);
  assert.equal(bmp.structuredContent.type, "image");
  const truncated = await tool.execute("bytes", { path: "large-bytes.txt" });
  assert.match(textOf(truncated), /\[Showing lines 1-\d+ of 500 \(.* limit\)\. Use offset=\d+ to continue\.\]/);
  assert.equal(truncated.structuredContent, textOf(truncated));
});

test("custom operations use the same access path for images and text", async t => {
  const cwd = await workspace(t);
  const asked = [];
  const files = new Map([
    [join(cwd, "notes.txt"), Buffer.from("hello")],
    [join(cwd, "pixel.png"), TINY_PNG],
  ]);
  const tool = createReadTool(cwd, {
    operations: {
      async access(path) {
        asked.push(["access", path]);
        if (!files.has(path)) throw Object.assign(new Error("missing"), { code: "ENOENT" });
      },
      async readFile(path) {
        asked.push(["readFile", path]);
        return files.get(path);
      },
      async detectImageMimeType(path) {
        asked.push(["detect", path]);
        return path.endsWith(".png") ? "image/png" : null;
      },
    },
  });
  const text = await tool.execute("custom-text", { path: "notes.txt" });
  const image = await tool.execute("custom-image", { path: "pixel.png" });
  assert.equal(text.structuredContent, "hello");
  assert.equal(image.structuredContent.note, "Read image file pixel.png [image/png]");
  assert.equal(image.content.some(block => block.type === "image"), true);
  assert.deepEqual(asked.filter(item => item[1].endsWith("notes.txt")).map(item => item[0]), ["access", "detect", "readFile"]);
  assert.deepEqual(asked.filter(item => item[1].endsWith("pixel.png")).map(item => item[0]), ["access", "detect", "readFile"]);
});

test("image and text reads share workspace checks", async t => {
  const cwd = await workspace(t);
  await writeFile(join(cwd, "notes.txt"), "hello");
  await writeFile(join(cwd, "pixel.png"), TINY_PNG);
  const tool = createReadTool(cwd);
  await assert.rejects(tool.execute("escape-text", { path: "../notes.txt" }), /Outside authorized workspace|ENOENT|Invalid/);
  await assert.rejects(tool.execute("escape-image", { path: "../pixel.png" }), /Outside authorized workspace|ENOENT|Invalid/);
});

test("read keeps offset and limit windows for text", async t => {
  const cwd = await workspace(t);
  await writeFile(join(cwd, "lines.txt"), Array.from({ length: 8 }, (_, i) => "Line " + (i + 1)).join("\n"));
  const tool = createReadTool(cwd);
  const sliced = await tool.execute("window", { path: "lines.txt", offset: 3, limit: 2 });
  assert.equal(textOf(sliced), "Line 3\nLine 4\n\n[4 more lines in file. Use offset=5 to continue.]");
  assert.equal(sliced.structuredContent, textOf(sliced));
  await assert.rejects(tool.execute("past", { path: "lines.txt", offset: 20 }), /Offset 20 is beyond end of file/);
});

test("oversized sparse images are rejected before a full read", async t => {
  const cwd = await workspace(t);
  const huge = join(cwd, "huge.png");
  await sparseFile(huge, TINY_PNG, IMAGE_READ_MAX_BYTES + 1);
  const tool = createReadTool(cwd);
  await assert.rejects(tool.execute("huge-image", { path: "huge.png" }), /Image exceeds 16MiB limit/);
});

test("text larger than the image cap still streams with limit", async t => {
  const cwd = await workspace(t);
  await sparseFile(join(cwd, "huge.txt"), Buffer.from("alpha\nbeta\n"), IMAGE_READ_MAX_BYTES + 4096);
  const tool = createReadTool(cwd);
  const result = await tool.execute("huge-text", { path: "huge.txt", limit: 2 });
  assert.match(textOf(result), /^alpha\nbeta\n\n\[\d+ more lines in file\. Use offset=3 to continue\.\]$/);
});

test("custom readFile buffers larger than the image cap are rejected", async t => {
  const cwd = await workspace(t);
  const huge = Buffer.alloc(IMAGE_READ_MAX_BYTES + 1);
  TINY_PNG.copy(huge);
  const tool = createReadTool(cwd, {
    operations: {
      async access() {},
      async readFile() { return huge; },
      async detectImageMimeType() { return "image/png"; },
    },
  });
  await assert.rejects(tool.execute("custom-huge", { path: "pixel.png" }), /Image exceeds 16MiB limit/);
});

test("aborted reads fail without skipping workspace checks", async t => {
  const cwd = await workspace(t);
  await writeFile(join(cwd, "notes.txt"), "hello");
  await writeFile(join(cwd, "pixel.png"), TINY_PNG);
  const tool = createReadTool(cwd);
  const aborted = AbortSignal.abort();
  await assert.rejects(tool.execute("abort-text", { path: "notes.txt" }, aborted), /aborted/i);
  await assert.rejects(tool.execute("abort-image", { path: "pixel.png" }, aborted), /aborted/i);
  await assert.rejects(tool.execute("abort-escape", { path: "../notes.txt" }, aborted), /aborted|Outside authorized workspace|ENOENT|Invalid/);
});

test("custom streams stop and close when aborted", async t => {
  const cwd = await workspace(t);
  const controller = new AbortController();
  let closed = false;
  let chunks = 0;
  const tool = createReadTool(cwd, {
    operations: {
      async access() {},
      async readFile() { return Buffer.alloc(0); },
      async *createReadStream(_path, { signal }) {
        assert.equal(signal, controller.signal);
        try {
          while (true) {
            chunks++;
            if (chunks === 3) controller.abort();
            yield Buffer.from("line\n");
          }
        } finally {
          closed = true;
        }
      },
    },
  });
  await assert.rejects(tool.execute("abort-stream", { path: "notes.txt" }, controller.signal), /aborted/i);
  assert.equal(closed, true);
  assert.equal(chunks, 3);
});
