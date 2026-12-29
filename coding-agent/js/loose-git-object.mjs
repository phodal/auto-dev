import { Buffer } from "node:buffer";
import { createHash } from "node:crypto";
import { closeSync, constants, fstatSync, openSync, readSync } from "node:fs";
import { inflateSync } from "node:zlib";

const limit = 64 * 1024;

// Kotlin checks the path against the checkout. Bound the read and inflation
// independently and verify the complete Git object before interpreting it.
export function readLooseGitObject(path, id) {
  const fd = openSync(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK);
  try {
    const stat = fstatSync(fd);
    if (!stat.isFile() || stat.size < 1 || stat.size > limit) return undefined;
    const input = Buffer.alloc(stat.size);
    let offset = 0;
    while (offset < input.length) {
      const n = readSync(fd, input, offset, input.length - offset, null);
      if (n === 0) return undefined;
      offset += n;
    }
    const raw = inflateSync(input, { maxOutputLength: limit });
    const hash = createHash(id.length === 40 ? "sha1" : "sha256").update(raw).digest("hex");
    return hash === id ? raw.toString("latin1") : undefined;
  } finally {
    closeSync(fd);
  }
}
