import {
  ModelRuntime, type CreateAgentSessionServicesOptions, type CreateModelRuntimeOptions, type ModelsStore,
} from "../../coding-agent/js/model-runtime.mjs";
import {
  FileModelsStore, openFileModelsStore,
  type AbsoluteModelsStoreJsonPath, type FileModelsStoreHost, type FileModelsStoreOptions,
} from "../../coding-agent/js/models-store.mjs";
import type { AuthStorageBackend, AuthStorageLockResult } from "../../coding-agent/js/auth-storage.mjs";
import type { FileAuthLockfile } from "../../coding-agent/js/file-auth-storage.mjs";
import {
  ProjectTrustStore, getProjectTrustOptions, getProjectTrustParentPath, hasTrustRequiringProjectResources,
  type ProjectTrustHost, type ProjectTrustLockfile, type ProjectTrustOption, type ProjectTrustStoreEntry,
} from "../../coding-agent/js/project-trust.mjs";
import {
  convertToPng, createImageProcessor, detectSupportedImageMimeType, formatDimensionNote,
  normalizeToolResultImages, processImage, resizeImage,
  type ImageContentBlock, type ImageProcessor, type PhotonImageCodec, type ProcessImageResult, type ResizedImage,
} from "../../coding-agent/js/image-normalization.mjs";
import { createImageWorker, type ImageWorker } from "../../coding-agent/js/image-worker.mjs";
import { createExecCommand, execCommand, type ExecHost, type ExecResult } from "../../coding-agent/js/exec.mjs";

const storePath: AbsoluteModelsStoreJsonPath = "/var/tmp/local-catalog/models-store.json";
const windowsStorePath: AbsoluteModelsStoreJsonPath = "C:\\catalog\\models-store.json";
const photonUrl = new URL("file:///opt/photon/photon.mjs");

const lockfile: FileAuthLockfile = {
  lockSync() { return () => {}; },
  async lock() { return async () => {}; },
};

const trustLock: ProjectTrustLockfile = {
  lockSync() { return () => {}; },
};

const backend: AuthStorageBackend = {
  withLock<T>(fn: (current: string | undefined) => AuthStorageLockResult<T>): T {
    return fn("{}").result;
  },
  async withLockAsync<T>(fn: (current: string | undefined) => Promise<AuthStorageLockResult<T>>): Promise<T> {
    return (await fn("{}")).result;
  },
};

const modelsHost: FileModelsStoreHost = {
  fs: {
    existsSync() { return false; },
    mkdirSync() { return undefined; },
    readFileSync() { return "{}"; },
    writeFileSync() {},
    lstatSync() { return { isFile() { return true; }, isDirectory() { return false; } }; },
    realpathSync(path) { return path; },
    statSync() {
      return { dev: 1, ino: 1, size: 2, isFile() { return true; }, isDirectory() { return false; } };
    },
  },
  path: {
    isAbsolute(path) { return path.startsWith("/") || path.includes(":\\"); },
    dirname(path) { return path.slice(0, Math.max(path.lastIndexOf("/"), path.lastIndexOf("\\"))); },
    basename(path) { return path.slice(Math.max(path.lastIndexOf("/"), path.lastIndexOf("\\")) + 1); },
    join(...parts) { return parts.join("/"); },
  },
  lockfile,
  platform() { return "linux"; },
};

const trustHost: ProjectTrustHost = {
  fs: {
    existsSync() { return false; },
    mkdirSync() { return undefined; },
    openSync() { return 3; },
    fstatSync() { return { isFile() { return true; }, dev: 1, ino: 1, size: 2 }; },
    readFileSync() { return new Uint8Array(); },
    writeFileSync() {},
    closeSync() {},
    renameSync() {},
    unlinkSync() {},
    realpathSync(path) { return path; },
    statSync() { return { isFile() { return true; }, isDirectory() { return false; } }; },
    lstatSync(_path, options) {
      options.throwIfNoEntry.valueOf();
      return undefined;
    },
  },
  path: {
    isAbsolute(path) { return path.startsWith("/"); },
    dirname(path) { return path.slice(0, path.lastIndexOf("/")) || "/"; },
    basename(path) { return path.slice(path.lastIndexOf("/") + 1); },
    join(...parts) { return parts.join("/"); },
    resolve(...parts) { return parts.join("/"); },
  },
  platform: "linux",
  lockfile: trustLock,
  homeDir: "/home/editor",
};

const photon: PhotonImageCodec = {
  PhotonImage: function PhotonImage() {},
  resize() { return null; },
};

const execHost: ExecHost = {
  spawn() { return {}; },
  buffer: { constants: { MAX_STRING_LENGTH: 1024 } },
  StringDecoder: class {
    write() { return ""; }
    end() { return ""; }
  },
  signals: { SIGTERM: 15 },
  os: { constants: { signals: { SIGTERM: 15 } } },
};

function inspectImage(result: ProcessImageResult) {
  if (result.ok) {
    result.data.toUpperCase();
    result.mimeType.toUpperCase();
    result.hints.map(hint => hint.toUpperCase());
  } else result.message.toUpperCase();
  return result;
}

export async function client() {
  const fileStore = new FileModelsStore(storePath, { lockfile });
  const opened = openFileModelsStore(windowsStorePath, { lockfile, host: modelsHost });
  const fromStorage = FileModelsStore.fromStorage(backend, storePath, { lockfile });
  const stored: ModelsStore = fileStore;
  await stored.write("dynamic", { models: [], checkedAt: 1 }, { signal: undefined });
  (await stored.read("dynamic"))?.models.map(model => model.id.toUpperCase());
  await opened.delete("dynamic");
  await fromStorage.read("missing");

  const openModelsStore = (path: AbsoluteModelsStoreJsonPath): ModelsStore =>
    openFileModelsStore(path, { lockfile });
  const runtimeOptions = {
    modelsPath: null, allowModelNetwork: false, modelsStorePath: storePath, openModelsStore,
  } satisfies CreateModelRuntimeOptions;
  const runtime = await ModelRuntime.create(runtimeOptions);
  const injected = {
    modelsPath: null, modelsStore: fileStore, modelsStorePath: storePath, openModelsStore,
  } satisfies CreateModelRuntimeOptions;
  const skipped = {
    modelsPath: null, modelsStorePath: null, openModelsStore,
  } satisfies CreateModelRuntimeOptions;
  await ModelRuntime.create(injected).then(created => created.close());
  await ModelRuntime.create(skipped).then(created => created.close());
  const sessionOptions = {
    cwd: "/var/tmp/session", modelsPath: null, modelsStorePath: storePath, openModelsStore,
  } satisfies CreateAgentSessionServicesOptions;
  sessionOptions.openModelsStore?.(storePath);
  await runtime.close();

  const trust = new ProjectTrustStore("/var/tmp/agent", { lockfile: trustLock });
  const hosted = new ProjectTrustStore("/var/tmp/agent", { lockfile: trustLock, host: trustHost, homeDir: "/home/editor" });
  const decision = trust.get("/var/tmp/project");
  decision?.valueOf();
  const entry: ProjectTrustStoreEntry | null = hosted.getEntry("/var/tmp/project");
  entry?.path.toUpperCase();
  trust.set("/var/tmp/project", true);
  trust.setMany([{ path: "/var/tmp/project", decision: null }]);
  hasTrustRequiringProjectResources("/var/tmp/project", { homeDir: "/home/editor" }).valueOf();
  const options: ProjectTrustOption[] = getProjectTrustOptions("/var/tmp/project", { includeSessionOnly: true });
  options.map(option => option.label.toUpperCase());
  getProjectTrustParentPath("/var/tmp/project")?.toUpperCase();

  const processor: ImageProcessor = createImageProcessor({ photon });
  const plain = createImageProcessor();
  const bytes = new Uint8Array([0x89, 0x50, 0x4e, 0x47]);
  inspectImage(await processor.processImage(bytes, "image/png", { autoResizeImages: false }));
  const resized: ResizedImage | null = await processor.resizeImage(bytes, "image/png", { maxWidth: 100 });
  resized?.wasResized.valueOf();
  const blocks: ImageContentBlock[] = [{ type: "text", text: "ok" }, { type: "image", data: "", mimeType: "image/png" }];
  (await processor.normalizeToolResultImages(blocks)).map(block => block.type.toUpperCase());
  (await processor.convertToPng("", "image/png"))?.mimeType.toUpperCase();
  (await processor.loadPngTranscoder())?.("", "image/png");
  inspectImage(await processImage(bytes, "image/bmp"));
  await resizeImage(bytes, "image/png");
  await normalizeToolResultImages(blocks, { autoResizeImages: true });
  await convertToPng("", "image/jpeg");
  await plain.convertToPng("", "image/jpeg");
  formatDimensionNote({
    data: "", mimeType: "image/png", originalWidth: 2, originalHeight: 1, width: 2, height: 1, wasResized: false,
  });
  detectSupportedImageMimeType(bytes)?.toUpperCase();

  const worker: ImageWorker = createImageWorker({ photonUrl });
  inspectImage(await worker.processImage(bytes, "image/png"));
  await worker.resizeImage(bytes, "image/png");
  await worker.normalizeToolResultImages(blocks);
  await worker.convertToPng("", "image/png");
  await worker.dispose();
  createImageWorker({ photonUrl: photonUrl.href });

  const run = createExecCommand(execHost);
  const result: ExecResult = await run("echo", ["ok"], "/var/tmp", {
    timeout: 10, maxBuffer: 32, signal: undefined, cwd: "/var/tmp",
  });
  result.stdout.toUpperCase();
  result.truncated.valueOf();
  await execCommand("echo", [], "/var/tmp");
  return { fileStore, trust, processor, worker, result };
}

export function checkContracts(
  store: FileModelsStore, trust: ProjectTrustStore, processor: ImageProcessor, worker: ImageWorker,
) {
  store.read("dynamic");
  trust.get("/var/tmp/project");
  processor.processImage(new Uint8Array(), "image/png");
  worker.dispose();
  const options: FileModelsStoreOptions = { lockfile };
  openFileModelsStore(storePath, options);
  // @ts-expect-error File models stores require an explicit path and lockfile or storage.
  new FileModelsStore();
  // @ts-expect-error File models stores cannot omit lockfile or storage.
  new FileModelsStore(storePath);
  // @ts-expect-error Relative models-store paths are not absolute JSON files.
  new FileModelsStore("models-store.json", { lockfile });
  // @ts-expect-error File models stores need lockfile.lock and lockSync.
  new FileModelsStore(storePath, { lockfile: { lockSync() { return () => {}; } } });
  // @ts-expect-error openModelsStore returns a store, not a Promise.
  const asyncOpen: CreateModelRuntimeOptions = { modelsStorePath: storePath, openModelsStore: async () => store };
  // @ts-expect-error Session store paths stay absolute JSON files.
  const relativeSession: CreateAgentSessionServicesOptions = { cwd: "/tmp/session", modelsStorePath: "models-store.json" };
  // @ts-expect-error Project trust stores require lockfile.lockSync.
  new ProjectTrustStore("/var/tmp/agent");
  // @ts-expect-error Project trust probes require an injected homeDir.
  hasTrustRequiringProjectResources("/var/tmp/project");
  // @ts-expect-error Trust decisions are true, false or null.
  trust.set("/var/tmp/project", "yes");
  // @ts-expect-error Photon codecs need PhotonImage and resize.
  createImageProcessor({ photon: {} });
  // @ts-expect-error Image processors take bytes, not base64 text.
  processImage("iVBOR", "image/png");
  // @ts-expect-error Successful image results require mimeType.
  inspectImage({ ok: true, data: "", hints: [] });
  // @ts-expect-error Image workers require an explicit photonUrl.
  createImageWorker();
  // @ts-expect-error Image workers require photonUrl.
  createImageWorker({});
  // @ts-expect-error Worker image calls take bytes, not strings.
  worker.processImage("png", "image/png");
  // @ts-expect-error Exec hosts must supply spawn.
  createExecCommand({});
  // @ts-expect-error execCommand requires command, args and cwd.
  execCommand("echo");
  // @ts-expect-error execCommand args are a string list.
  execCommand("echo", "ok", "/var/tmp");
  // @ts-expect-error maxBuffer is a number.
  execCommand("echo", [], "/var/tmp", { maxBuffer: "32" });
  void asyncOpen; void relativeSession;
  return store;
}
