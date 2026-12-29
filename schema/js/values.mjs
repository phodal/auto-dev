import * as kotlin from "../build/dist/js/developmentLibrary/autodev3-schema.mjs";

if (typeof kotlin.jsEqual !== "function" || typeof kotlin.jsSchemaFormats !== "function") {
  throw new Error("Compiled Kotlin schema values are required");
}

export const equal = kotlin.jsEqual;
export const formats = kotlin.jsSchemaFormats();
