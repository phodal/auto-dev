import { injectModelCatalog } from "../ai/js/catalog.mjs";
import { MODELS, IMAGE_MODELS, CLASSIFIER_MODELS } from "../../build/pi-reference/packages/ai/src/models.generated.ts";

// Inject only the pinned catalog data. Model lookup, pricing and thinking semantics live in KMP.
injectModelCatalog(MODELS, IMAGE_MODELS, CLASSIFIER_MODELS);
export * from "../ai/js/catalog.mjs";
export { normalizeContext } from "../ai/js/transcript.mjs";
