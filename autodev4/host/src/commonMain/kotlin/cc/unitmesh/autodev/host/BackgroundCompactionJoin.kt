package cc.unitmesh.autodev.host

import kotlinx.coroutines.Job

/** Wait for a cancelled background compaction without requiring a suspend close(). */
internal expect fun joinJobBlocking(job: Job)
