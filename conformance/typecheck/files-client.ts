import type { ImageContent } from "../../agent/js/index.mjs";
import type { OAuthCredentials } from "../../ai/js/oauth.mjs";
import {
  processFileArguments, processLoadedFileArguments,
  type FileArgumentImage, type FileArgumentsHost, type LoadedFileArgument,
  type ProcessFileOptions, type ProcessImageResult, type ProcessedFiles,
} from "../../coding-agent/js/file-arguments.mjs";
import {
  discoverAndLoadExtensions, loadExtensions,
  type TrustedExtensionLoadOptions, type TrustedLoadExtensionsResult,
} from "../../coding-agent/js/trusted-extensions.mjs";

const host: FileArgumentsHost = {
  cwd: "/workspace",
  resolveReadPath(fileArg, cwd) { return cwd + "/" + fileArg; },
  resolve(path) { return path; },
  exists() { return true; },
  stat() { return { size: 4 }; },
  readFile() { return new Uint8Array([1, 2, 3, 4]); },
};

const loadedFile: LoadedFileArgument = {
  absolutePath: "/workspace/notes.txt",
  bytes: new Uint8Array([72, 105]),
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
  const options = {
    host,
    autoResizeImages: false,
    processImage(bytes, mimeType, imageOptions) {
      bytes.byteLength.toFixed();
      mimeType.toUpperCase();
      imageOptions.autoResizeImages.valueOf();
      return inspectImage({ ok: true, data: "", mimeType, hints: [] });
    },
  } satisfies ProcessFileOptions;
  const files: ProcessedFiles = await processFileArguments(["notes.txt", "shot.png"], options);
  files.text.toUpperCase();
  files.images.map((image: FileArgumentImage) => image.mimeType.toUpperCase());
  const attachment: ImageContent = files.images[0] ?? { type: "image", data: "", mimeType: "image/png" };
  attachment.data.toUpperCase();
  const loaded = await processLoadedFileArguments([loadedFile, { ...loadedFile, bytes: new ArrayBuffer(2) }]);
  loaded.images.map(image => image.type);
  await processLoadedFileArguments([loadedFile], { autoResizeImages: true });
  const trusted = {
    sdkImport: true,
    typeboxUrl: "file:///workspace/typebox.mjs",
    agentDir: "/agent",
    importer: async source => {
      source.toUpperCase();
      return { default() {} };
    },
  } satisfies TrustedExtensionLoadOptions;
  const discovered: TrustedLoadExtensionsResult = await discoverAndLoadExtensions([], "/workspace", "/agent", trusted);
  discovered.warnings.map(item => item.warning.toUpperCase());
  discovered.errors.map(item => item.error.toUpperCase());
  discovered.extensions.map(extension => extension.path.toUpperCase());
  await discovered.reload();
  await discovered.dispose();
  const explicit = await loadExtensions(["plugin.mjs"], "/workspace", { sdkImport: false });
  explicit.runtime.flagValues.set("verbose", true);
  await explicit.dispose();
  const tokens: OAuthCredentials = { access: "access", refresh: "refresh", expires: 1 };
  tokens.access.toUpperCase();
  return { files, loaded, discovered, explicit };
}

export function checkContracts(hostAccess: FileArgumentsHost, files: ProcessedFiles) {
  processFileArguments(["notes.txt"], { host: hostAccess });
  processLoadedFileArguments([{ absolutePath: "/workspace/a.txt", bytes: new Uint8Array() }]);
  files.images.map(image => image.data);
  // @ts-expect-error File processing requires an explicit host.
  processFileArguments(["notes.txt"]);
  // @ts-expect-error Host access is required even when resize is set.
  processFileArguments(["notes.txt"], { autoResizeImages: true });
  // @ts-expect-error Hosts must implement readFile.
  processFileArguments(["notes.txt"], { host: { cwd: "/workspace", resolveReadPath() { return ""; }, exists() { return true; }, stat() { return { size: 1 }; } } });
  // @ts-expect-error File arguments are a path list.
  processFileArguments("notes.txt", { host: hostAccess });
  // @ts-expect-error Loaded files need bytes, not text.
  processLoadedFileArguments([{ absolutePath: "/workspace/a.txt", bytes: "hi" }]);
  // @ts-expect-error Image attachments use the image block type.
  const badImage: FileArgumentImage = { type: "text", data: "", mimeType: "image/png" };
  // @ts-expect-error Successful image processing requires mimeType.
  inspectImage({ ok: true, data: "", hints: [] });
  // @ts-expect-error Trusted discovery needs cwd and agentDir.
  discoverAndLoadExtensions([]);
  // @ts-expect-error Trusted loadExtensions takes cwd as the second argument.
  loadExtensions(["plugin.mjs"], { cwd: "/workspace" });
  // @ts-expect-error sdkImport is a boolean opt-in.
  loadExtensions(["plugin.mjs"], "/workspace", { sdkImport: "yes" });
  // @ts-expect-error TypeBox fallbacks are file URL strings.
  loadExtensions(["plugin.mjs"], "/workspace", { typeboxUrl: 1 });
  // @ts-expect-error Trusted results expose warnings as a required list.
  const missingWarnings: TrustedLoadExtensionsResult = { extensions: [], errors: [], runtime: undefined as never };
  return { badImage, missingWarnings };
}
