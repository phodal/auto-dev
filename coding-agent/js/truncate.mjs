import * as sdk from "../../js-sdk/runtime/coding-agent.mjs";

export const DEFAULT_MAX_BYTES = sdk.jsDefaultMaxBytes.get();
export const DEFAULT_MAX_LINES = sdk.jsDefaultMaxLines.get();
export const GREP_MAX_LINE_LENGTH = sdk.jsGrepMaxLineLength.get();
export const {
  jsFormatSize: formatSize, jsSliceHead: sliceHead, jsSliceTail: sliceTail,
  jsTruncateHead: truncateHead, jsTruncateTail: truncateTail, jsTruncateLine: truncateLine,
} = sdk;
