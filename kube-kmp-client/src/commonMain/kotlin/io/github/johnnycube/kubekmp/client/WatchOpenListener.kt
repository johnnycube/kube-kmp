package io.github.johnnycube.kubekmp.client

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Learns when the server accepted a watch. Put it into the coroutine context of the code that collects
 * [KubeClient.watch] or [KubeClient.watchTable]:
 *
 * ```kotlin
 * withContext(WatchOpenListener { println("watching") }) { client.watch(target, options).collect { ... } }
 * ```
 *
 * [KtorKubeClient] calls [onOpen] once per watch, when the server answered it with a 2xx, before the first event
 * and in the collector's coroutine; never for a watch the server refused. A quiet collection may send no event
 * for minutes, and a server without bookmarks none at all, so this is the only sign that a watch is running.
 * `FakeKubeClient` calls it when a watch opens. Other implementations of [KubeClient] may never call it.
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
