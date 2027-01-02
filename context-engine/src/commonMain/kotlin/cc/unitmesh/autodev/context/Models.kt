package cc.unitmesh.autodev.context

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** In-memory or host-supplied workspace snapshot. Paths use `/` separators. */
data class SourceFile(val path: String, val text: String)

fun interface ContextWorkspace {
    fun files(): List<SourceFile>
    fun head(): String? = null
}

data class CommitRecord(
    val sha: String,
    val parent: String?,
    val time: String,
    val subject: String,
    val body: String,
    val files: List<String>,
    val insertions: Int = 0,
    val deletions: Int = 0,
)

fun interface GitHistory {
    fun commits(limit: Int): List<CommitRecord>
}

enum class MemoryKind { PROCEDURAL, DECISION, CONSTRAINT, FACT }

enum class MemoryState { PENDING, ACTIVE, REVOKED }

data class MemoryRecord(
    val id: Long,
    val kind: MemoryKind,
    val content: String,
    val state: MemoryState,
    val files: List<String> = emptyList(),
    val symbols: List<String> = emptyList(),
)

interface MemoryStore {
    fun list(): List<MemoryRecord>
    fun store(
        content: String,
        kind: MemoryKind,
        files: List<String> = emptyList(),
        symbols: List<String> = emptyList(),
    ): MemoryRecord
    fun review(id: Long, approve: Boolean): MemoryRecord
}

enum class EvidenceKind { CODE, TEST, DOCUMENT, COMMIT, APPROVED_MEMORY }

data class SearchHit(
    val path: String,
    val start: Int,
    val end: Int,
    val excerpt: String,
    val symbol: String?,
    val kind: EvidenceKind,
    val score: Double,
    val reason: String,
)

data class SearchResult(
    val query: String,
    val hits: List<SearchHit>,
)

data class TaskContextRequest(
    val query: String,
    val intent: String = "auto",
    val budgetBytes: Int? = null,
    val budgetTokens: Int? = null,
    val files: List<String> = emptyList(),
    val symbols: List<String> = emptyList(),
)

data class MemoryRecallRequest(
    val task: String,
    val budget: Int = 4096,
    val limit: Int? = null,
    val files: List<String> = emptyList(),
    val symbols: List<String> = emptyList(),
)

@Serializable
data class MemoryRecallResult(
    val text: String,
    val selected: List<Long>,
    @SerialName("over_budget") val overBudget: List<Long>,
    val bytes: Int,
)

data class RecallInspection(
    val actual: MemoryRecallResult,
    val preview: MemoryRecallResult,
)

@Serializable
data class TaskEvidence(
    val source: String,
    val path: String? = null,
    val start: Int? = null,
    val end: Int? = null,
    val excerpt: String? = null,
    val symbol: String? = null,
    val sha: String? = null,
    val parent: String? = null,
    val time: String? = null,
    val subject: String? = null,
    val body: String? = null,
    val files: List<String> = emptyList(),
    val id: Long? = null,
    val kind: String? = null,
    val content: String? = null,
    val reason: String? = null,
)

@Serializable
data class TaskContext(
    val workspace: String,
    val head: String?,
    val intent: String,
    val untrusted: Boolean = true,
    @SerialName("limit_bytes") val limitBytes: Int,
    @SerialName("used_bytes") val usedBytes: Int,
    @SerialName("limit_tokens") val limitTokens: Int? = null,
    @SerialName("used_tokens") val usedTokens: Int? = null,
    @SerialName("omitted_lines") val omittedLines: Int,
    val omitted: Int,
    val coverage: String,
    val evidence: List<TaskEvidence>,
)

class ContextEngineException(message: String) : IllegalArgumentException(message)
