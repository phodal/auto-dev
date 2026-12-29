import { parentPort, workerData } from "node:worker_threads";
import { createImageProcessor } from "./image-normalization.mjs";

const module = await import(workerData.photonUrl);
const processor = createImageProcessor({ photon: module.default ?? module });
parentPort.on("message", async ({ id, method, args }) => {
  try {
    const result = await processor[method](...args);
    if (result === args[0]) parentPort.postMessage({ id, unchanged: true });
    else parentPort.postMessage({ id, result });
  } catch (error) {
    parentPort.postMessage({ id, error: error instanceof Error ? error.message : String(error) });
  }
});
