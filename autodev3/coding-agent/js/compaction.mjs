import * as sdk from "../build/dist/js/developmentLibrary/autodev3-coding-agent.mjs";

export const DEFAULT_COMPACTION_SETTINGS = sdk.jsDefaultCompactionSettings.get();
export const SUMMARIZATION_SYSTEM_PROMPT = sdk.jsSummarizationSystemPrompt.get();
export const {
  jsCalculateContextTokens: calculateContextTokens,
  jsCollectEntriesForBranchSummary: collectEntriesForBranchSummary,
  jsComputeFileLists: computeFileLists,
  jsCreateFileOps: createFileOps,
  jsEstimateContextTokens: estimateContextTokens,
  jsEstimateProjectedContextTokens: estimateProjectedContextTokens,
  jsEstimateTokens: estimateTokens,
  jsExtractFileOpsFromMessage: extractFileOpsFromMessage,
  jsFindCutPoint: findCutPoint,
  jsFindTurnStartIndex: findTurnStartIndex,
  jsFormatFileOperations: formatFileOperations,
  jsGetLastAssistantUsage: getLastAssistantUsage,
  jsGetSummarizationFailure: getSummarizationFailure,
  jsPrepareBranchEntries: prepareBranchEntries,
  jsPrepareCompaction: prepareCompaction,
  jsSerializeConversation: serializeConversation,
  jsShouldCompact: shouldCompact,
} = sdk;

// Bind the host provider without embedding a model registry or reading credentials here.
export function withCompletion(completeSimple) {
  function bound(invoke, arity) {
    return (...args) => {
      args.length = arity;
      return invoke(...args, completeSimple);
    };
  }
  return {
    completeSummarization: bound(sdk.jsCompleteSummarization, 6),
    generateSummary: bound(sdk.jsGenerateSummary, 14),
    generateSummaryWithUsage: bound(sdk.jsGenerateSummaryWithUsage, 14),
    compact: bound(sdk.jsCompact, 12),
    generateBranchSummary: (entries, options) => sdk.jsGenerateBranchSummary(entries, {completeSimple, ...options}),
  };
}
