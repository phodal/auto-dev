// Only the pixel codec comes from the external dependency. All image policy runs in Kotlin.
import photon from "@silvia-odwyer/photon-node";
import { createImageProcessor } from "../coding-agent/js/image-normalization.mjs";
export { detectSupportedImageMimeType, formatDimensionNote } from "../coding-agent/js/image-normalization.mjs";

export const {
  resizeImage, processImage, convertToPng, loadPngTranscoder, normalizeToolResultImages,
} = createImageProcessor({ photon });
export { resizeImage as resizeImageInProcess };
