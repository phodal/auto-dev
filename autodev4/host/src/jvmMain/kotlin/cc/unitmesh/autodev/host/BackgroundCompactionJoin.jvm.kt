package cc.unitmesh.autodev.host

import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking

internal actual fun joinJobBlocking(job: Job) {
    runBlocking { job.join() }
}
