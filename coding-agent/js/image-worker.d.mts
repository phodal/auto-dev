import type {
  ImageContentBlock, ImageResizeOptions, ProcessImageOptions, ProcessImageResult, ResizedImage,
} from "./image-normalization.mjs";

export type {
  ImageContentBlock, ImageResizeOptions, ProcessImageOptions, ProcessImageResult, ResizedImage,
};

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
