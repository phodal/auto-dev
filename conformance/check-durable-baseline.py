#!/usr/bin/env python3
"""Verify discovery and execution of named Durable contracts in Gradle JUnit XML."""
import argparse
import sys
from pathlib import Path
from xml.etree import ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
LIVE = {
    "livePostgresHonorsFencingAndIdempotentSubmissionWhenConfigured",
    "livePostgresOrdersConcurrentAdmissionWithoutStealingTheLease",
    "livePostgresRedeliversAfterModelAndHostCommitCrashes",
}
# Keep this small. Each method is a sentinel for a distinct, documented guarantee.
CONTRACTS = {
    "durable": {
        "durable.workflow.DurableWorkflowTest": [
            "invalidPersistedPrefixCannotSkipAnApprovalOrRestartAnUncertainStep",
            "approvalDeadlineIsFixedAcrossRestartAndWinsTheExactTie",
            "unknownUnsafeEffectCanOnlyBeVerifiedEvenAfterAnotherCrash",
            "receiptAndCompletionCommitOrRollBackTogether",
        ],
        "durable.StoreTaskRunnerTest": [
            "onlyOneConcurrentClaimReservesThePhase",
            "aLateCheckpointOrResultCannotResurrectACancelledTask",
            "interruptIsIdempotentAndCannotOverwriteCancellationOrCompletion",
            "completionCommitsDocumentWritesWithTheTaskBoundary",
            "receiptCompletionCommitsTaskDocumentAndReceiptTogether",
            "rejectedReceiptSignatureRollsBackTaskReceiptAndDocuments",
            "lateReceiptCompletionAfterCancellationFailsWithoutEvidence",
            "executionEvidenceFromAnotherSessionOrTaskIsRejected",
            "signalBeforeParkIsDurableAndDoesNotReplaceTheFirstPayload",
            "aParkedUnsafeTaskSurvivesRecoveryAndWakesAtItsDeadline",
            "allAndAnyJoinsWakeInsideTheChildsCompletionCommit",
        ],
        "durable.MemoryDurableStoreTest": [
            "expiredLeaseCanBeTakenOverAndTheOldWriterIsFenced",
            "journalSeqsStayContiguousPerRowAcrossSelectionOnlyCommit",
            "submissionInsideCommitSeesOwnWritesAndRollsBackOnFailure",
        ],
    },
    "storage-sqlite": {
        "storage.sqlite.SqliteDurableStoreTest": [
            "receiptUnknownAndConflictSurviveRestart", "expiredLeaseAllowsHandoff",
            "readOnlyViewReadsActiveWalAndNeverWrites",
        ],
        "storage.sqlite.WorkflowSqliteTest": [
            "approvalAndItsAbsoluteDeadlineSurviveDiskReopen",
            "rejectedReceiptCannotAdvanceTheWorkflowAndConfirmedResultIsReusable",
        ],
    },
    "storage-postgres": {"storage.postgres.PostgresContractTest": [
        "schemaDeclaresLeaseJournalReceiptMemoAndTaskTables", "livePostgresHonorsFencingAndIdempotentSubmissionWhenConfigured",
    ]},
    "host": {
        "host.DurableModelRequestsTest": [
            "interruptedDispatchKeepsItsIdButLaterTurnsAndBranchesGetNewTasks",
            "cleanupRequiresMatchingArchivedOwnerAndSubmission",
        ],
        "host.jvm.SessionSupervisorTest": [
            "serviceShutdownReleasesTheLeaseAndRetainsTheOriginalSubmission",
            "sqliteShutdownDuringReadAndItsReplayKeepsTheChildClaimable",
            "fullSchedulerKeepsItsPositionWhenTheOldestSessionCannotBeOpened",
            "newArrivalsCannotStarveAnOlderSessionWhoseHeadJustAdvanced",
            "supervisedEffectsInOneBatchWaitForThePreviousReceipt",
            "redeliveryCannotAcknowledgeAnAnswerFromADifferentBranch",
            "unknownWriteBlocksSubsequentCommandsAndLegacyResume",
            "onlyMatchingConfirmedEffectsMayAdvanceAnInterruptedTurn",
        ],
        "host.jvm.CheckExecutionTest": [
            "successRecordsEvidenceAndOrdinalAndSurvivesReopen",
            "failingRunnerLeavesUnknownReceiptAndRecoveryRefusesRetry",
            "mismatchedSignatureRollsBackTaskReceiptAndDocument",
            "verificationRequiresCompleteCountsAndNoUnknownEffects",
            "invalidLatestEvidenceDoesNotExposeAnEarlierPass",
            "malformedExtraReceiptCannotExposeAnEarlierPass",
            "cancellingTheCheckCoroutinePreservesTheReservation",
        ],
        "host.jvm.GitCheckInputsTest": ["copyHashesWrittenBytesAndIgnoresLaterSourceChanges"],
        "host.jvm.CheckEvidenceTest": ["detectsMissingReport", "detectsSwappedReports"],
        "host.jvm.NodeTestRunnerTest": [
            "twoPassingNodeTestsAreCountedAsTwoPassed", "emptySuiteDiscoversNothingAndIsNeverAPass",
            "failingTestIsCountedAsFailed", "skippedTestIsCountedAsSkippedAndNotPassed",
            "boundedFailureDiagnosticsPreserveAllFailedCounts",
        ],
        "host.jvm.SqliteSessionTest": ["killedProcessReplaysReadAndDoesNotRepeatWriteOrProcess"],
        "host.jvm.SessionDirectoryTest": ["unstartedClaimCanBeReleasedAndUnknownIntentsSurviveRestart"],
        "host.DurableRecoveryTest": [
            "requestIdReturnsTheOriginalSubmissionWithoutASecondRun",
            "completedRequestRetainsItsAttemptAndAnswerAfterNextTurn",
            "aCancelledOwnerCannotBeRevivedByTheHostFinallyBlock",
            "retryOfStoppedPromptRetainsItsAbortedResultAndUnsentInput",
            "retryOfAnUnknownWriteOutcomeIsRefusedWithoutADurableEffect",
            "unknownWriteCannotBeRetriedWithAFreshCallId",
            "staleSubmissionReadCannotReplaceAnAlreadyCommittedAnswer",
            "legacyPendingWithJournaledWorkCannotInventANewAttempt",
            "concurrentPromptsWithDifferentRequestIdsOnTheSameHostOnlyAcceptOneSubmission",
            "legacyCompletedSubmissionWithoutResultFieldsIsRejectedOnRetry",
            "repeatedPromptAfterCancellationReturnsTheSameCancelledResultWithoutReRunningTheModel",
        ],
        "host.jvm.SqliteEffectCrashTest": [
            "crashBeforeEffectKeepsClaimUnknown", "crashAfterEffectDoesNotRepeatTheWrite",
            "lostResponseReplaysCommittedSubmissionAcrossProcesses",
        ],
    },
    "gateway": {
        "gateway.GatewayTest": [
            "submitIsIdempotentForTheSameRequestId", "lateJoinWatchSendsSnapshotThenDeltaAndReconnectsFromAfterSeq",
            "reconnectRepairsSelectionEvenWithoutANewJournalEntry", "lastEventIdRepairsSelectionAndReplaysOnlyUnseenEntries",
        ],
        "gateway.GatewayBoundaryTest": [
            "completedTurnWithAnOrphanDoesNotResumeOrTouchOtherTasks",
            "pendingWithoutAnyTaskIsDeliveredEvenWithACompletedPreviousTurn",
        ],
        "gateway.CloudGatewayTest": [
            "enqueueIsIndependentOfHostAndRunningDuplicatesKeepTheirHandle",
            "accessIsCheckedBeforeEveryReadWriteAndWatchAndTargetsCannotBeOverridden",
            "localRoutesDoNotReadOrReconcileSupervisedSessions",
            "approvalReleasesLeaseAndDuplicatesAreReadOnly",
        ],
        "gateway.InboxContractTest": [
            "memoryInboxUsesTheSameLeaseAndOrderingContract",
            "twoSqliteConnectionsObserveTheSameHeadAndFencing",
            "livePostgresOrdersConcurrentAdmissionWithoutStealingTheLease",
        ],
        "gateway.SupervisorCrashTest": [
            "sqliteRedeliversAfterModelAndHostCommitCrashes",
            "livePostgresRedeliversAfterModelAndHostCommitCrashes",
        ],
    },
    "worker": {"worker.WorkerProcessTest": [
        "duplicateLiveInvocationIsRejectedAndCannotHideTheFirstCancellationTarget",
    ]},
}


def verify(root, require_postgres):
    errors = []
    for module, classes in CONTRACTS.items():
        task = "jvmTest" if module in {"durable", "host"} else "test"
        directory = root / module / "build/test-results" / task
        for suffix, methods in classes.items():
            name = "cc.unitmesh.autodev." + suffix
            path = directory / f"TEST-{name}.xml"
            if not path.is_file():
                errors.append(f"missing report: {path}")
                continue
            cases = ET.parse(path).findall("./testcase")
            for method in methods:
                matches = [case for case in cases if case.get("classname") == name
                           and case.get("name") in {method, method + "[jvm]"}]
                identity = f"{name}.{method}"
                if len(matches) != 1:
                    errors.append(f"{identity}: expected once, found {len(matches)} in {path}")
                    continue
                case = matches[0]
                if case.find("failure") is not None or case.find("error") is not None:
                    errors.append(f"{identity}: failed in {path}")
                elif case.find("skipped") is not None:
                    if method in LIVE and not require_postgres:
                        print(f"SKIPPED {identity} (live PostgreSQL unverified)")
                    else:
                        errors.append(f"{identity}: skipped in {path}")
                else:
                    print(f"PASS {identity}")
    return errors


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--require-postgres", action="store_true", help="Reject a skipped live database test")
    args = parser.parse_args()
    problems = verify(ROOT, args.require_postgres)
    for problem in problems:
        print(problem, file=sys.stderr)
    sys.exit(1 if problems else 0)
