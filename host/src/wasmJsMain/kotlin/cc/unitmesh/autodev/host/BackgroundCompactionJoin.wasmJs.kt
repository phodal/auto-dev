package cc.unitmesh.autodev.host

import kotlinx.coroutines.Job

internal actual fun joinJobBlocking(job: Job) {
    // Wasm cannot block the event loop. close() already requested cancellation.
}
