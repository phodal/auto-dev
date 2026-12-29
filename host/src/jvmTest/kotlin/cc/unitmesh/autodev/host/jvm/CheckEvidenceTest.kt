package cc.unitmesh.autodev.host.jvm

import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.io.path.deleteRecursively
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CheckEvidenceTest {
    private val json = Json { encodeDefaults = true; explicitNulls = true }

    private val scratch = Files.createTempDirectory("check-reports-").toRealPath()
    private fun tempDir(): Path = Files.createTempDirectory(scratch, "reports-")

    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    @AfterTest fun cleanup() = scratch.deleteRecursively()

    private fun counts(
        discovered: Int = 3,
        executed: Int = 3,
        passed: Int = 3,
        failed: Int = 0,
        skipped: Int = 0,
    ) = CheckCounts(discovered, executed, passed, failed, skipped)

    private fun invocation(
        sessionId: String = "session-1",
        taskId: String = "task-1",
        attemptId: String = "attempt-1",
        callId: String = "call-1",
    ) = CheckInvocation(
        sessionId = sessionId,
        taskId = taskId,
        attemptId = attemptId,
        callId = callId,
        workspace = "/tmp/workspace",
        target = "local",
        backend = "gradle",
        source = "build-script",
        artifact = ArtifactVersion("abc123", "f".repeat(64), 2, listOf("src/A.kt")),
        runner = "./gradlew",
        command = listOf("./gradlew", ":host:jvmTest"),
        startedAtMillis = 1_000L,
        ordinal = 1L,
    )

    private fun report(
        invocation: CheckInvocation = invocation(),
        exitCode: Int = 0,
        checkCounts: CheckCounts? = counts(),
        truncated: Boolean = false,
        endedAtMillis: Long = 2_000L,
    ) = CheckReport(
        invocation = invocation,
        endedAtMillis = endedAtMillis,
        result = CheckResult(exitCode, checkCounts, "ok output", truncated),
    )

    @Test
    fun writesDigestNamedReportAndValidates() {
        val directory = tempDir()
        val store = CheckReports(directory)
        val evidence = store.write(report())

        assertTrue(evidence.report.file.endsWith(".json"))
        assertFalse(evidence.report.file.contains('/'))
        assertFalse(evidence.report.file.contains('\\'))
        assertFalse(evidence.report.file.contains(".."))
        assertEquals(64, evidence.report.sha256.length)
        assertTrue(evidence.report.bytes > 0)
        assertTrue(store.valid(evidence))

        val onDisk = directory.resolve(evidence.report.file)
        assertTrue(Files.isRegularFile(onDisk))
        assertEquals(json.encodeToString(report()), Files.readString(onDisk))
    }

    @Test
    fun detectsReportModification() {
        val directory = tempDir()
        val store = CheckReports(directory)
        val evidence = store.write(report())
        val onDisk = directory.resolve(evidence.report.file)
        val original = json.decodeFromString<CheckReport>(Files.readString(onDisk))
        val tampered = original.copy(
            result = original.result.copy(counts = CheckCounts(1, 1, 1, 0, 0)),
        )
        Files.writeString(onDisk, json.encodeToString(tampered), StandardOpenOption.TRUNCATE_EXISTING)

        assertFalse(store.valid(evidence))
        // Even an evidence record updated to match the new bytes does not match the identity digest.
        assertFalse(store.valid(evidence.copy(counts = CheckCounts(1, 1, 1, 0, 0))))
    }

    @Test
    fun detectsMissingReport() {
        val directory = tempDir()
        val store = CheckReports(directory)
        val evidence = store.write(report())
        Files.delete(directory.resolve(evidence.report.file))

        assertFalse(store.valid(evidence))
    }

    @Test
    fun detectsSwappedReports() {
        val directory = tempDir()
        val store = CheckReports(directory)
        val first = store.write(report(invocation = invocation(callId = "call-1"), exitCode = 0))
        val second = store.write(
            report(invocation = invocation(callId = "call-2"), exitCode = 1, checkCounts = counts(passed = 2, failed = 1)),
        )

        val firstPath = directory.resolve(first.report.file)
        val secondPath = directory.resolve(second.report.file)
        val firstBytes = Files.readAllBytes(firstPath)
        Files.write(firstPath, Files.readAllBytes(secondPath), StandardOpenOption.TRUNCATE_EXISTING)
        Files.write(secondPath, firstBytes, StandardOpenOption.TRUNCATE_EXISTING)

        assertFalse(store.valid(first))
        assertFalse(store.valid(second))
        // Pointing one evidence at the other's report reference must fail as well.
        assertFalse(store.valid(first.copy(report = second.report)))
    }

    @Test
    fun rejectsDuplicateWriteForSameInvocation() {
        val directory = tempDir()
        val store = CheckReports(directory)
        val first = store.write(report())
        assertFailsWith<java.nio.file.FileAlreadyExistsException> {
            store.write(report(exitCode = 1))
        }
        // The original report is untouched and still valid.
        assertTrue(store.valid(first))
    }

    @Test
    fun rejectsPathTraversalInStoredEvidence() {
        val directory = tempDir()
        val store = CheckReports(directory)
        val evidence = store.write(report())

        assertFalse(store.valid(evidence.copy(report = evidence.report.copy(file = "../${evidence.report.file}"))))
        assertFalse(store.valid(evidence.copy(report = evidence.report.copy(file = "/etc/passwd"))))
        assertFalse(store.valid(evidence.copy(report = evidence.report.copy(file = "sub/${evidence.report.file}"))))
        assertFalse(store.valid(evidence.copy(report = evidence.report.copy(file = "${evidence.report.file}/x"))))
    }

    @Test
    fun rejectsSymlinkedReport() {
        val directory = tempDir()
        val store = CheckReports(directory)
        val evidence = store.write(report())
        val onDisk = directory.resolve(evidence.report.file)
        val moved = directory.resolve("moved.json")
        Files.move(onDisk, moved)
        Files.createSymbolicLink(onDisk, moved)

        assertFalse(store.valid(evidence))
        // A symlink target is never written through.
        assertFailsWith<java.nio.file.FileAlreadyExistsException> { store.write(report()) }
    }

    @Test
    fun rejectsOversizedReport() {
        val directory = tempDir()
        val store = CheckReports(directory)
        val huge = report().copy(result = CheckResult(0, counts(), "x".repeat(3 * 1024 * 1024), true))
        assertFailsWith<IllegalStateException> { store.write(huge) }

        val evidence = store.write(report())
        val onDisk = directory.resolve(evidence.report.file)
        Files.write(onDisk, ByteArray(3 * 1024 * 1024) { 'a'.code.toByte() }, StandardOpenOption.TRUNCATE_EXISTING)
        assertFalse(store.valid(evidence.copy(report = evidence.report.copy(bytes = 3L * 1024 * 1024))))
    }

    @Test
    fun countsMustStayWithinBoundsAndNotOverflow() {
        assertFailsWith<IllegalArgumentException> { CheckCounts(-1, 0, 0, 0, 0) }
        assertFailsWith<IllegalArgumentException> { CheckCounts(1, 2, 0, 0, 0) }
        assertFailsWith<IllegalArgumentException> { CheckCounts(2, 2, 2, 1, 0) }
        assertFailsWith<IllegalArgumentException> { CheckCounts(2, 1, 0, 0, 2) }
        assertFailsWith<IllegalArgumentException> { CheckCounts(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, 0) }
        assertFailsWith<IllegalArgumentException> { CheckCounts(Int.MAX_VALUE, Int.MAX_VALUE - 1, Int.MAX_VALUE, 0, 1) }

        assertTrue(CheckCounts(Int.MAX_VALUE, Int.MAX_VALUE, Int.MAX_VALUE, 0, 0).allPassed)
        assertFalse(CheckCounts(3, 2, 2, 0, 1).allPassed)
        assertFalse(CheckCounts(3, 3, 2, 1, 0).allPassed)
    }

    @Test
    fun zeroTestsIsLegalButNeverPassed() {
        val zero = CheckCounts(0, 0, 0, 0, 0)
        assertFalse(zero.allPassed)

        val directory = tempDir()
        val store = CheckReports(directory)
        val evidence = store.write(report(checkCounts = zero, exitCode = 0))
        assertTrue(store.valid(evidence))
        assertNotNull(evidence.counts)
        assertFalse(evidence.counts.allPassed)

        // A report without counts is also never read as a pass.
        val noCounts = store.write(report(invocation = invocation(callId = "call-2"), checkCounts = null))
        assertTrue(store.valid(noCounts))
        assertNull(noCounts.counts)
    }

    @Test
    fun rejectsEvidenceWhoseFieldsDisagreeWithReport() {
        val directory = tempDir()
        val store = CheckReports(directory)
        val evidence = store.write(report())

        assertFalse(store.valid(evidence.copy(exitCode = 1)))
        assertFalse(store.valid(evidence.copy(truncated = true)))
        assertFalse(store.valid(evidence.copy(counts = counts(passed = 2, failed = 1))))
        assertFalse(store.valid(evidence.copy(endedAtMillis = 2_001L)))
        assertFalse(store.valid(evidence.copy(invocation = invocation(callId = "call-9"))))
        assertFalse(store.valid(evidence.copy(invocation = invocation(sessionId = "session-2"))))
    }

    @Test
    fun writeFailureLeavesNoValidReport() {
        val directory = tempDir()
        val store = CheckReports(directory)
        val evidence = store.write(report())
        val onDisk = directory.resolve(evidence.report.file)
        Files.delete(onDisk)
        // A plain directory at the expected path makes CREATE_NEW fail.
        Files.createDirectories(onDisk)

        assertFailsWith<java.io.IOException> { store.write(report()) }
        assertTrue(Files.isDirectory(onDisk))
        assertFalse(store.valid(evidence))
        assertEquals(1, Files.list(directory).use { it.toList() }.size)
    }

    @Test
    fun rejectsSymlinkedReportDirectory() {
        val real = tempDir()
        val link = Files.createSymbolicLink(tempDir().resolve("link"), real)
        val store = CheckReports(link)
        assertFailsWith<IllegalStateException> { store.write(report()) }
    }
}
