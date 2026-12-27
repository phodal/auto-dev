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

export interface ImageWorker {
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
  dispose(): Promise<void>;
}

/** photonUrl must be a file URL to a caller-installed Photon module. */
export declare function createImageWorker(options: { photonUrl: string | URL }): ImageWorker;
