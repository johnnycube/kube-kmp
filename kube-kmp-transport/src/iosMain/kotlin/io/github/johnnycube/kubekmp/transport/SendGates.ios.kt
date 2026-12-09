package io.github.johnnycube.kubekmp.transport

import kotlin.random.Random

/** Darwin's URL session has no hook where a request leaves its queue: the client's check before it is the last one. */
internal actual fun engineAsksGates(engine: Any): Boolean = false

/** No engine asks gates or marks here, so the value is never checked; it only has to differ between calls. */
@OptIn(ExperimentalStdlibApi::class)
internal actual fun newGateToken(): String = Random.nextBytes(16).toHexString()

/** No engine of this platform has the fence. */
internal actual fun refusedByFence(error: Throwable): Boolean = false
