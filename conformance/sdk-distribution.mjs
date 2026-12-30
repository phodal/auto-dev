import { execFile } from "node:child_process";
import { cp, mkdtemp, rm } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";

const root = fileURLToPath(new URL("../", import.meta.url));
const tsc = join(root, "build/js/node_modules/typescript/bin/tsc");
const execute = promisify(execFile);

for (const variant of ["development", "production"]) {
  test(`isolated ${variant} SDK resolves public exports and types`, async t => {
    const cwd = await mkdtemp(join(tmpdir(), "autodev-sdk-"));
    t.after(() => rm(cwd, { recursive: true, force: true }));
    await cp(join(root, "conformance/sdk-client"), cwd, { recursive: true });
    await cp(join(root, "js-sdk/build/distributions", variant), join(cwd, "node_modules/@unit-mesh/autodev-sdk"), { recursive: true });
    const run = async (...args) => {
      try { await execute(process.execPath, args, { cwd, timeout: 30000 }); }
      catch (error) { throw new Error(error.stdout + error.stderr, { cause: error }); }
    };
    await run("client.mjs", "node");
    await run("--conditions=browser", "client.mjs", "browser");
    const flags = [tsc, "--noEmit", "--strict", "--target", "esnext", "--module", "nodenext", "client.mts"];
    await run(...flags, "node.mts");
    await run(...flags, "--customConditions", "browser", "browser.mts");
  });
}
