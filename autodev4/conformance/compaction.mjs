import { completeSimple } from "@earendil-works/pi-ai/compat";
import { withCompletion } from "../coding-agent/js/compaction.mjs";

export * from "../coding-agent/js/compaction.mjs";
export const {
  completeSummarization, generateSummaryWithUsage, generateSummary, generateBranchSummary, compact,
} = withCompletion(completeSimple);
