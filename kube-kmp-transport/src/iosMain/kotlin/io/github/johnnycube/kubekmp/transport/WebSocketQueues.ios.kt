package io.github.johnnycube.kubekmp.transport

import kotlinx.coroutines.Job

/** Darwin: Ktor's session waits for each send to complete, so there is no queue of its own to read. Not verified. */
internal actual fun platformQueuedBytes(call: Job): Long? = null
