package io.github.johnnycube.kubekmp.client

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Learns when the server answered a watch with a 2xx. Install it on the watch flow with `flowOn`, so that only
 * the watch sees it and not the code that collects it:
 *
 * ```kotlin
 * client.watch(target, options).flowOn(WatchOpenListener { println("watching") }).collect { ... }
 * ```
 *
 * [KtorKubeClient] calls [onOpen] once per watch, when the server answered it with a 2xx, before the first event
 * and in the watch's coroutine; never for a watch the server refused. A quiet collection may send no event for
 * minutes, and a server without bookmarks none at all, so this is the only sign that a watch is running. A 2xx
 * does not yet mean the watch works: the server may follow it at once with an `ERROR` event, for example 410
 * Gone from the watch cache for a resource version that is too old. Wait a moment before trusting it, as the
 * informer does. `FakeKubeClient` calls it when a watch opens. Other implementations of [KubeClient] may never
 * call it.
 *
 * Every watch collected in a context that holds the listener calls it. With `withContext` around the collector,
 * a watch that the collector opens would call it too. A flow that opens other watches before the one it
 * reports, such as an [io.github.johnnycube.kubekmp.client.informer.InformerSource] that looks something up
 * first, must hide the listener from them, for example with `flowOn(WatchOpenListener {})` on those watches.
 *
 * The informer uses it to show the data as current again after a reconnect, before the first event arrives.
 * [onOpen] must not throw; an exception fails the watch.
 */
public class WatchOpenListener(
    /** Called when the server accepted the watch. */
    public val onOpen: suspend () -> Unit,
) : AbstractCoroutineContextElement(Key) {
    /** The key of the element. */
    public companion object Key : CoroutineContext.Key<WatchOpenListener>
}
