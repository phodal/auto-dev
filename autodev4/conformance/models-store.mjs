import { createRequire } from "node:module";
import { FileModelsStore as Store } from "../coding-agent/js/models-store.mjs";
const require = createRequire(new URL("../../build/pi-reference/packages/coding-agent/package.json", import.meta.url));
const lockfile = require("proper-lockfile");

export class FileModelsStore extends Store {
  constructor(path) { super(path, { lockfile }); }
}
