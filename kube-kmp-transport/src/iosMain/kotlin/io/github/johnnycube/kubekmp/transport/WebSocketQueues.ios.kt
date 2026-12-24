package io.github.johnnycube.kubekmp.transport

import kotlinx.coroutines.Job

/** Darwin: Ktor's session waits for each send to complete, so there is no queue of its own to read. Not verified. */
internal actual fun platformQueuedBytes(call: Job): Long? = null

/** Darwin: cancelling Ktor's session cancels the task. Not verified. */
internal actual fun platformAbort(call: Job): Boolean = false

/** Darwin: the limit becomes the task's maximum message size. Not verified. */
internal actual fun platformTakesFrameLimit(engine: Any): Boolean = true
