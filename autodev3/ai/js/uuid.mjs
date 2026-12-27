import { JsUuidV7 } from "../build/dist/js/developmentLibrary/autodev3-ai.mjs";

const generator = new JsUuidV7();

export function uuidv7(timestampMs) {
  if (timestampMs != null && !Number.isInteger(timestampMs)) {
    throw new RangeError("UUIDv7 timestamp must be an integer between 0 and 281474976710655");
  }
  return generator.generate(timestampMs ?? null);
}
