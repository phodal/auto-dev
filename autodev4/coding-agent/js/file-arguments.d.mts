/** 宿主读到的图片处理结果，形状与会话 processImage 一致。 */
export type ProcessImageResult =
  | { ok: true; data: string; mimeType: string; hints: string[] }
  | { ok: false; message: string };

export interface FileArgumentImage {
  type: "image";
  data: string;
  mimeType: string;
}

export interface ProcessedFiles {
  text: string;
  images: FileArgumentImage[];
}

export interface LoadedFileArgument {
  /** 已解析的绝对路径，写入 <file name="...">。 */
  absolutePath: string;
  bytes: Uint8Array | ArrayBuffer;
}

/**
 * 显式宿主能力。适配器不会自行读盘，也不会 process.exit。
 * exists 对缺失返回 false；stat/readFile 失败会变成错误。
 */
export interface FileArgumentsHost {
  cwd: string;
  resolveReadPath(fileArg: string, cwd: string): string;
  /** 可选。缺省时直接使用 resolveReadPath 的结果。Pi CLI 会再 path.resolve。 */
  resolve?(path: string): string;
  exists(absolutePath: string): boolean | Promise<boolean>;
  stat(absolutePath: string): { size: number } | Promise<{ size: number }>;
  readFile(absolutePath: string): Uint8Array | ArrayBuffer | Promise<Uint8Array | ArrayBuffer>;
}

export interface ProcessFileOptions {
  /** 默认 true。Pi CLI 在 prepareInitialMessage 里传 false，把缩放留给会话。 */
  autoResizeImages?: boolean;
  host: FileArgumentsHost;
  /**
   * 可选。缺省走 Kotlin 内置图像处理。
   * 测试若需对照 Pi，由接线方注入 Pi 的 processImage；生产代码不引用 Pi。
   */
  processImage?(
    bytes: Uint8Array,
    mimeType: string,
    options: { autoResizeImages: boolean },
  ): ProcessImageResult | Promise<ProcessImageResult>;
}

export interface ProcessLoadedFileOptions {
  autoResizeImages?: boolean;
  processImage?: ProcessFileOptions["processImage"];
}

/**
 * 接线约定：
 * 1. 先编译 coding-agent JS 库，确认导出 jsProcessLoadedFileArguments。
 * 2. 用 parseArgs().fileArgs 调用本函数；把返回的 text/images 交给已有 buildInitialMessage。
 * 3. host 必须由调用方提供。可用现有 resolveReadPath，但读文件只能走 host.readFile。
 * 4. 缺文件、读失败、缺宿主、缺 Kotlin 导出时抛错，不退出进程。
 * 5. 空文件跳过。文本去 BOM 后包成 <file name="绝对路径">。图片成功则附加 image，失败只写提示。
 */
export declare function processFileArguments(
  fileArgs: readonly string[],
  options: ProcessFileOptions,
): Promise<ProcessedFiles>;

/** 宿主已读完字节时使用。仍要求已编译的 Kotlin 导出。 */
export declare function processLoadedFileArguments(
  files: readonly LoadedFileArgument[],
  options?: ProcessLoadedFileOptions,
): Promise<ProcessedFiles>;
