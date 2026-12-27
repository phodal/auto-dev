package cc.unitmesh.autodev.coding.paths

sealed interface PathProbeResult<out T, out E> {
    data class Found<T>(val answer: T) : PathProbeResult<T, Nothing>
    data class Missing<E>(val absence: E? = null) : PathProbeResult<Nothing, E>
    data class Failed<E>(val error: E) : PathProbeResult<Nothing, E>
}

data class PathLookup<T, E>(val candidate: PathCandidate, val result: PathProbeResult<T, E>?)

suspend fun <T, E> findExisting(
    candidates: List<PathCandidate>,
    checkAbort: () -> Unit,
    probe: suspend (String) -> PathProbeResult<T, E>,
): PathLookup<T, E> {
    val written = candidates.first()
    if (candidates.size == 1) return PathLookup(written, null)
    var absence: E? = null
    for (candidate in candidates) {
        checkAbort()
        val result = probe(candidate.absolutePath)
        checkAbort()
        when (result) {
            is PathProbeResult.Missing -> if (absence == null) absence = result.absence
            else -> return PathLookup(candidate, result)
        }
    }
    return PathLookup(written, PathProbeResult.Missing(absence))
}

/** The probe returns false for absence only. Other outcomes retain the spelling for the caller. */
fun resolveReadPath(candidates: List<PathCandidate>, probe: (String) -> Boolean): String =
    (candidates.firstOrNull { probe(it.absolutePath) } ?: candidates.first()).absolutePath
