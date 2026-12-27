import { JsImageProcessor, jsFormatDimensionNote } from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

export { jsFormatDimensionNote as formatDimensionNote };
export { jsDetectSupportedImageMimeType as detectSupportedImageMimeType }
  from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

export function createImageProcessor({ photon } = {}) {
  const kernel = new JsImageProcessor(photon);
  return Object.freeze({
    processImage: kernel.process.bind(kernel),
    resizeImage: kernel.resize.bind(kernel),
    normalizeToolResultImages: kernel.normalize.bind(kernel),
    convertToPng: async (data, mimeType) => kernel.png(data, mimeType),
    loadPngTranscoder: async () => photon == null ? undefined :
      (data, mimeType) => kernel.png(data, mimeType ?? "")?.data ?? null,
  });
}

export const { processImage, resizeImage, normalizeToolResultImages, convertToPng } = createImageProcessor();
