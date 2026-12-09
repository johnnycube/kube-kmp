package io.github.johnnycube.kubekmp.transport

/** Darwin's URL session has no hook where a request leaves its queue: the client's check before it is the last one. */
internal actual fun engineAsksGates(engine: Any): Boolean = false
