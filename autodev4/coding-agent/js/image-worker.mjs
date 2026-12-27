import { Worker } from "node:worker_threads";
import { fileURLToPath } from "node:url";

/** Lazy, disposable Node transport. A session explicitly grants a local, trusted codec. */
export function createImageWorker({ photonUrl } = {}) {
  const url = URL.parse(photonUrl);
  if (url?.protocol !== "file:" || url.hostname) throw new TypeError("photonUrl must be an explicit file URL");
  fileURLToPath(url);
  const pending = new Map();
  let worker, closing, sequence = 0;

  function rejectPending(error) {
    for (const { reject } of pending.values()) reject(error);
    pending.clear();
  }

  function start() {
    const current = new Worker(new URL("./image-worker-entry.mjs", import.meta.url), {
      workerData: { photonUrl: url.href }, execArgv: [],
    });
    current.on("message", ({ id, error, result, unchanged }) => {
      const request = pending.get(id);
      if (!request) return;
      pending.delete(id);
      if (error != null) request.reject(new Error(error));
      else request.resolve(unchanged ? request.original : result);
      if (!pending.size) current.unref();
    });
    current.on("error", error => {
      if (worker === current) {
        worker = undefined;
        rejectPending(error);
      }
    });
    current.on("exit", code => {
      if (worker !== current) return;
      worker = undefined;
      rejectPending(new Error("Image worker exited with code " + code));
    });
    return current;
  }

  const invoke = method => (...args) => new Promise((resolve, reject) => {
    if (closing) throw new Error("Image worker has been disposed");
    const id = ++sequence;
    const transfers = [];
    if (method === "processImage" || method === "resizeImage") {
      // Copy exactly the supplied view. Never detach the caller's pooled Buffer.
      args[0] = Uint8Array.from(args[0]);
      transfers.push(args[0].buffer);
    }
    const current = worker ??= start();
    current.ref();
    try {
      current.postMessage({ id, method, args }, transfers);
      pending.set(id, { resolve, reject, original: args[0] });
    } catch (error) {
      if (!pending.size) current.unref();
      reject(error);
    }
  });

  return {
    processImage: invoke("processImage"),
    resizeImage: invoke("resizeImage"),
    normalizeToolResultImages: invoke("normalizeToolResultImages"),
    convertToPng: invoke("convertToPng"),
    dispose() {
      if (!closing) {
        rejectPending(new Error("Image worker has been disposed"));
        closing = worker ? worker.terminate().then(() => {}) : Promise.resolve();
        worker = undefined;
      }
      return closing;
    },
  };
}
