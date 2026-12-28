/** Pixel codec owned by one host. Missing PhotonImage or resize fails at construction. */
export interface PhotonImageCodec {
  PhotonImage: unknown;
  resize(...args: readonly unknown[]): unknown;
}

export interface ImageResizeOptions {
  maxWidth?: number;
  maxHeight?: number;
  maxBytes?: number;
  jpegQuality?: number;
}

export interface ProcessImageOptions {
  autoResizeImages?: boolean;
  resizeOptions?: ImageResizeOptions;
}

export type ProcessImageResult =
  | { ok: true; data: string; mimeType: string; hints: string[] }
  | { ok: false; message: string };

export interface ResizedImage {
  data: string;
  mimeType: string;
  originalWidth: number;
  originalHeight: number;
  width: number;
  height: number;
  wasResized: boolean;
}

export interface ImageContentBlock {
  type: string;
  text?: string;
  data?: string;
  mimeType?: string;
}

export interface CreateImageProcessorOptions {
  photon?: PhotonImageCodec;
}

export interface ImageProcessor {
  processImage(
    bytes: Uint8Array, mimeType: string, options?: ProcessImageOptions,
  ): Promise<ProcessImageResult>;
  resizeImage(
    bytes: Uint8Array, mimeType: string, options?: ImageResizeOptions,
  ): Promise<ResizedImage | null>;
  normalizeToolResultImages(
    content: ImageContentBlock[], options?: ProcessImageOptions,
  ): Promise<ImageContentBlock[]>;
  convertToPng(data: string, mimeType: string): Promise<{ data: string; mimeType: string } | null>;
  loadPngTranscoder(): Promise<((data: string, mimeType?: string) => string | null) | undefined>;
}

/** Each processor keeps its own optional Photon module. Omitted photon stays codec-free. */
export declare function createImageProcessor(options?: CreateImageProcessorOptions): ImageProcessor;

export declare function formatDimensionNote(result: ResizedImage): string | undefined;
export declare function detectSupportedImageMimeType(bytes: Uint8Array): string | null;

export declare function processImage(
  bytes: Uint8Array, mimeType: string, options?: ProcessImageOptions,
): Promise<ProcessImageResult>;
export declare function resizeImage(
  bytes: Uint8Array, mimeType: string, options?: ImageResizeOptions,
): Promise<ResizedImage | null>;
export declare function normalizeToolResultImages(
  content: ImageContentBlock[], options?: ProcessImageOptions,
): Promise<ImageContentBlock[]>;
export declare function convertToPng(
  data: string, mimeType: string,
): Promise<{ data: string; mimeType: string } | null>;
