package io.github.johnnycube.kubekmp.client.informer

import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ObjectKey
import io.github.johnnycube.kubekmp.core.TableRow
import io.github.johnnycube.kubekmp.core.WatchEvent

/** How a store identifies the items it keeps. */
public interface ItemIdentity<in T> {
    /** Key inside the collection, or null for items that cannot be stored (no name). */
    public fun key(item: T): ObjectKey?

    /** `metadata.uid`, or null. */
    public fun uid(item: T): String?

    /** `metadata.resourceVersion`, or null. */
    public fun resourceVersion(item: T): String?
}

/** Identity of plain objects. */
public object KubeObjectIdentity : ItemIdentity<KubeObject> {
    override fun key(item: KubeObject): ObjectKey? = item.key

    override fun uid(item: KubeObject): String? = item.uid

    override fun resourceVersion(item: KubeObject): String? = item.resourceVersion
}

/** Identity of Table rows, through the object of the row. Rows without object cannot be stored. */
public object TableRowIdentity : ItemIdentity<TableRow> {
    override fun key(item: TableRow): ObjectKey? = item.obj?.key

    override fun uid(item: TableRow): String? = item.obj?.uid

    override fun resourceVersion(item: TableRow): String? = item.obj?.resourceVersion
}

/**
 * The local copy of one collection, plumbing of [Informer]. A plain data structure without concurrency of its own: one owner
 * applies changes from a single coroutine.
 *
 * - Items without a key (no name) are never stored and are counted in [dropped], so they cannot collide
 *   under an empty key.
 * - Change detection compares uid and resource version, never the object trees, which are large and, from a
 *   hostile server, deeply nested.
 * - The store does not track resource versions of the collection: that is the informer's job, because the
 *   rules differ between a list, events and the initial events of a WatchList.
 */
@InternalKubeKmpApi
public class KeyedStore<T>(private val identity: ItemIdentity<T>) {
    private val items = LinkedHashMap<ObjectKey, T>()

    /** Items skipped because they had no key. */
    public var dropped: Int = 0
        private set

    /** Number of items. */
    public val size: Int get() = items.size

    /** The item with [key], or null. */
    public operator fun get(key: ObjectKey): T? = items[key]

    /** All keys, in insertion order. */
    public val keys: Set<ObjectKey> get() = items.keys.toSet()

    /** Replaces the whole content with [newItems] and returns the keys that disappeared. */
    public fun replace(newItems: List<T>): Set<ObjectKey> {
        val previous = items.keys.toMutableSet()
        items.clear()
        for (item in newItems) {
            val key = identity.key(item)
            if (key == null) {
                dropped++
                continue
            }
            items[key] = item
            previous.remove(key)
        }
        return previous
    }

    /** Applies one event and returns true when the visible content changed. Bookmarks change nothing. */
    public fun apply(event: WatchEvent<T>): Boolean = when (event) {
        is WatchEvent.Added -> put(event.obj)
        is WatchEvent.Modified -> put(event.obj)
        is WatchEvent.Deleted -> identity.key(event.obj)?.let { items.remove(it) != null } ?: false
        is WatchEvent.Bookmark -> false
    }

    /** An immutable copy in insertion order. */
    public fun snapshot(): List<T> = items.values.toList()

    private fun put(item: T): Boolean {
        val key = identity.key(item)
        if (key == null) {
            dropped++
            return false
        }
        val previous = items[key]
        if (previous != null && sameVersion(previous, item)) return false
        items[key] = item
        return true
    }

    private fun sameVersion(a: T, b: T): Boolean {
        val uid = identity.uid(a) ?: return false
        val version = identity.resourceVersion(a) ?: return false
        return uid == identity.uid(b) && version == identity.resourceVersion(b)
    }
}
