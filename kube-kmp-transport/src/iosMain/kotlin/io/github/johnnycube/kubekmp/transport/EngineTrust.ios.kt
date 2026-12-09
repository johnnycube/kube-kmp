package io.github.johnnycube.kubekmp.transport

import kotlin.experimental.ExperimentalNativeApi
import kotlin.native.ref.WeakReference

@OptIn(ExperimentalNativeApi::class)
internal actual fun weakly(engine: Any): () -> Any? {
    val reference = WeakReference(engine)
    return { reference.get() }
}
