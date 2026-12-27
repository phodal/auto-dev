import { transport } from "./openai-transport.mjs";
import { stream as responses, streamSimple as simple } from "../ai/js/responses.mjs";

export const stream = (model, context, options = {}) => responses(model, context, transport(model, options, "responses"));
export const streamSimple = (model, context, options = {}) => simple(model, context, transport(model, options, "responses"));
