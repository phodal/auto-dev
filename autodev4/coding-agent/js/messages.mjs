import * as sdk from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

export const COMPACTION_SUMMARY_PREFIX = sdk.jsCompactionSummaryPrefix.get();
export const COMPACTION_SUMMARY_SUFFIX = sdk.jsCompactionSummarySuffix.get();
export const BRANCH_SUMMARY_PREFIX = sdk.jsBranchSummaryPrefix.get();
export const BRANCH_SUMMARY_SUFFIX = sdk.jsBranchSummarySuffix.get();

export const {
  jsBashExecutionToText: bashExecutionToText,
  jsBashTruncationNote: bashTruncationNote,
  jsCreateBranchSummaryMessage: createBranchSummaryMessage,
  jsCreateCompactionSummaryMessage: createCompactionSummaryMessage,
  jsCreateCustomMessage: createCustomMessage,
  jsConvertToLlm: convertToLlm,
} = sdk;
