package io.github.johnnycube.kubekmp.transport

import java.lang.ref.WeakReference

internal actual fun weakly(engine: Any): () -> Any? {
    val reference = WeakReference(engine)
    return { reference.get() }
}
