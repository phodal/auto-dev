import assert from "node:assert/strict";
import { spawn } from "node:child_process";
import { createRequire } from "node:module";
import { join } from "node:path";
import { test } from "node:test";
import { pathToFileURL, fileURLToPath } from "node:url";
import { Worker } from "node:worker_threads";
import { createImageWorker } from "../coding-agent/js/image-worker.mjs";

const TINY_PNG_BASE64 =
  "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8DwHwAFBQIAX8jx0gAAAABJRU5ErkJggg==";
const scratch = fileURLToPath(new URL("../../build/sdk-image-worker/", import.meta.url));
const workerModule = new URL("../coding-agent/js/image-worker.mjs", import.meta.url).href;
const photon = pathToFileURL(createRequire(import.meta.url).resolve("@silvia-odwyer/photon-node"));
const missing = pathToFileURL(join(scratch, "no-such-photon.js"));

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

async function waitForExit(child, timeoutMs, hangMessage) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      child.kill("SIGKILL");
      reject(new Error(hangMessage));
    }, timeoutMs);
    child.once("exit", exitCode => {
      clearTimeout(timer);
      resolve(exitCode);
    });
    child.once("error", error => {
      clearTimeout(timer);
      reject(error);
    });
  });
}

test("createImageWorker requires an explicit file photonUrl", () => {
  assert.throws(() => createImageWorker(), /photonUrl must be an explicit file URL/);
  assert.throws(() => createImageWorker({}), /photonUrl must be an explicit file URL/);
  assert.throws(() => createImageWorker({ photonUrl: "https://example.invalid/photon.js" }), {
    message: "photonUrl must be an explicit file URL",
  });
  assert.throws(() => createImageWorker({ photonUrl: "./photon.js" }), {
    message: "photonUrl must be an explicit file URL",
  });
});

test("caller input bytes stay attached and concurrent worker calls settle", async t => {
  const host = createImageWorker({ photonUrl: photon.href });
  t.after(() => host.dispose());

  const original = Uint8Array.from(Buffer.from(TINY_PNG_BASE64, "base64"));
  const snapshot = Uint8Array.from(original);
  const [first, second] = await Promise.all([
    host.resizeImage(original, "image/png", { maxWidth: 100, maxHeight: 100, maxBytes: 1024 * 1024 }),
    host.processImage(tinyBmp(), "image/bmp", { autoResizeImages: false }),
  ]);
  assert.equal(original.byteLength, snapshot.byteLength);
  assert.equal(original[0], snapshot[0]);
  assert.equal(original.buffer.byteLength > 0, true);
  assert.notEqual(first, null);
  assert.equal(first.wasResized, false);
  assert.equal(first.data, TINY_PNG_BASE64);
  assert.equal(second.ok, true);
  assert.equal(second.mimeType, "image/png");

  const input = [{ type: "text", text: "no images here" }];
  const kept = await host.normalizeToolResultImages(input);
  assert.equal(kept, input);
  assert.deepEqual(kept, [{ type: "text", text: "no images here" }]);
  const png = await host.convertToPng(TINY_PNG_BASE64, "image/png");
  assert.equal(png.data, TINY_PNG_BASE64);
});

test("worker errors stay isolated and dispose waits for terminate", async t => {
  const host = createImageWorker({ photonUrl: photon.href });
  t.after(() => host.dispose());
  await host.convertToPng(TINY_PNG_BASE64, "image/png");

  const missing = createImageWorker({ photonUrl: pathToFileURL(join(scratch, "missing-photon.mjs")).href });
  t.after(() => missing.dispose());
  await assert.rejects(() => missing.convertToPng(TINY_PNG_BASE64, "image/png"));
  const stillOk = await host.convertToPng(TINY_PNG_BASE64, "image/png");
  assert.equal(stillOk.mimeType, "image/png");

  const originalTerminate = Worker.prototype.terminate;
  let pendingTerminations = 0;
  Worker.prototype.terminate = function terminate() {
    pendingTerminations++;
    return originalTerminate.apply(this, arguments).finally(() => {
      pendingTerminations--;
    });
  };
  try {
    await host.dispose();
    assert.equal(pendingTerminations, 0);
    await assert.rejects(() => host.convertToPng(TINY_PNG_BASE64, "image/png"), {
      message: "Image worker has been disposed",
    });
  } finally {
    Worker.prototype.terminate = originalTerminate;
  }
});

test("dispose during startup cancels pending requests without leaking an active worker", async () => {
  const host = createImageWorker({ photonUrl: photon });
  const pending = host.processImage(tinyBmp(), "image/bmp");
  const closed = host.dispose();
  assert.equal(closed, host.dispose());
  await assert.rejects(pending, /disposed/);
  await closed;
});

for (const state of ["idle", "unused", "failed"]) {
  test(state + " worker does not block CLI exit", async () => {
    const source = [
      "import { createImageWorker } from " + JSON.stringify(workerModule) + ";",
      "const host = createImageWorker({ photonUrl: process.argv[1] });",
      'const state = process.argv[2];',
      'if (state !== "unused") {',
      '  try {',
      '    const png = await host.convertToPng(process.argv[3], "image/png");',
      '    if (state === "failed" || !png) process.exitCode = 1;',
      '  } catch (error) { if (state !== "failed") throw error; }',
      '}',
    ].join("\n");
    const url = state === "failed" ? missing : photon;
    const child = spawn(process.execPath, ["--input-type=module", "-e", source, url.href, state, TINY_PNG_BASE64],
      { stdio: "ignore" });
    assert.equal(await waitForExit(child, 8000, state + " image worker blocked process exit"), 0);
  });
}
