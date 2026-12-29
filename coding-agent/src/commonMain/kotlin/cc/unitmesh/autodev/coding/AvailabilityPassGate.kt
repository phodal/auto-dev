package cc.unitmesh.autodev.coding

/**
 * Authorizes availability snapshot writes and error freshness.
 * A newer full or scoped pass owns the snapshot. Stale successes drop,
 * stale failures do not record, and cancellation never writes an error.
 * Concurrent scoped passes may commit independently per provider.
 */
internal class AvailabilityPassGate {
    class FullPass internal constructor(internal val seq: Int, val errorSeq: Int)
    class ScopedPass internal constructor(
        val providerId: String,
        internal val seq: Int,
        val errorSeq: Int,
    )

    private var snapshotSeq = 0
    private var errorSeq = 0
    private val providerSeq = mutableMapOf<String, Int>()

    var error: String? = null
        private set

    // A provider query reads live credentials without publishing a new catalog snapshot.
    fun beginQuery(): Int = ++errorSeq

    fun beginFull(): FullPass {
        val seq = ++snapshotSeq
        val nextError = ++errorSeq
        providerSeq.clear()
        return FullPass(seq, nextError)
    }

    fun beginScoped(providerId: String): ScopedPass {
        val seq = ++snapshotSeq
        val nextError = ++errorSeq
        providerSeq[providerId] = seq
        return ScopedPass(providerId, seq, nextError)
    }

    fun invalidate(providerId: String) {
        ++snapshotSeq
        ++errorSeq
        providerSeq.remove(providerId)
    }

    fun canCommitFull(pass: FullPass): Boolean = pass.seq == snapshotSeq

    fun canCommitScoped(pass: ScopedPass): Boolean = providerSeq[pass.providerId] == pass.seq

    fun acceptSuccess(errorSeq: Int) {
        if (errorSeq == this.errorSeq) error = null
    }

    fun acceptFailure(errorSeq: Int, aborted: Boolean, message: String) {
        if (errorSeq != this.errorSeq || aborted) return
        error = message
    }

    fun acceptScopedFailure(pass: ScopedPass, aborted: Boolean, message: String) {
        if (!canCommitScoped(pass)) return
        acceptFailure(pass.errorSeq, aborted, message)
    }

    fun providerGenerations(): Map<String, Int> = providerSeq.toMap()

    fun restoreProviderGenerations(saved: Map<String, Int>) {
        providerSeq.clear()
        providerSeq.putAll(saved)
    }
}
