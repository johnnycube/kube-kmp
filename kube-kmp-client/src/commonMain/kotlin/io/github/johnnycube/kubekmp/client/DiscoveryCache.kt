package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersion
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeMediaTypes
import io.github.johnnycube.kubekmp.core.ResourcePaths
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** The answer of a conditional discovery GET. */
public sealed interface DiscoveryFetch {
    /** A document and its `ETag`, if the server sent one. */
    public class Fetched(
        /** The parsed body. */
        public val document: JsonObject,
        /** The `ETag` header. */
        public val etag: String?,
    ) : DiscoveryFetch

    /** 304: the document sent with `If-None-Match` is still current. */
    public data object NotModified : DiscoveryFetch
}

/**
 * Performs discovery GETs for [DefaultDiscoveryCache]. The Ktor client implements it with the client's
 * credentials and limits; tests use a fake.
 */
public fun interface DiscoveryFetcher {
    /**
     * GET [path] with `Accept: `[accept] and, when [etag] is not null, `If-None-Match: `[etag]. Throws
     * [KubeException] on failure.
     */
    public suspend fun fetch(path: String, accept: String, etag: String?): DiscoveryFetch
}

/**
 * The discovery data of one cluster, cached.
 *
 * Contract: [index] answers from the cache and loads on first use; [refresh] revalidates every document with
 * its ETag, so an unchanged cluster costs only 304 answers; [resolve] refreshes once when a name is not
 * found (a CRD installed since the last load), at most once per refresh-on-miss interval. Concurrent callers
 * share one load.
 */
public interface DiscoveryCache {
    /** The cached index, loading it on first use. */
    public suspend fun index(): DiscoveryIndex

    /** Revalidates and returns the fresh index. */
    public suspend fun refresh(): DiscoveryIndex

    /** Resolves [input] like [DiscoveryIndex.resolve], refreshing once on a miss if the interval allows. */
    public suspend fun resolve(input: String): ApiResourceInfo?

    /** Forgets the index but keeps ETags; the next [index] revalidates. */
    public suspend fun invalidate()
}

/**
 * [DiscoveryCache] over a [DiscoveryFetcher]. Tries aggregated discovery first; when `/api` answers with the
 * legacy `APIVersions`, it walks the legacy documents, recording every group version that fails in
 * [DiscoveryIndex.failedGroupVersions] instead of failing the whole index.
 */
public class DefaultDiscoveryCache(
    private val fetcher: DiscoveryFetcher,
    private val refreshOnMissInterval: Duration = 30.seconds,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : DiscoveryCache {
    private class Cached(val document: JsonObject, val etag: String?)

    private val mutex = Mutex()
    private val documents = HashMap<String, Cached>()
    private var current: DiscoveryIndex? = null
    private var lastLoadMark: TimeMark? = null

    override suspend fun index(): DiscoveryIndex = mutex.withLock { current ?: load() }

    override suspend fun refresh(): DiscoveryIndex = mutex.withLock { load() }

    override suspend fun resolve(input: String): ApiResourceInfo? {
        index().resolve(input)?.let { return it }
        val refreshed = mutex.withLock {
            val mark = lastLoadMark
            if (mark != null && mark.elapsedNow() < refreshOnMissInterval) current else load()
        }
        return refreshed?.resolve(input)
    }

    override suspend fun invalidate() {
        mutex.withLock { current = null }
    }

    private suspend fun load(): DiscoveryIndex {
        val core = get("/api", KubeMediaTypes.AGGREGATED_DISCOVERY)
        val index = when (val coreDocument = DiscoveryDocuments.parse(core)) {
            is DiscoveryDocument.Aggregated -> {
                val groups = DiscoveryDocuments.parse(get("/apis", KubeMediaTypes.AGGREGATED_DISCOVERY))
                if (groups !is DiscoveryDocument.Aggregated) throw KubeException.Decode("/apis is not aggregated discovery while /api is")
                DiscoveryIndexBuilder().apply {
                    add(coreDocument)
                    add(groups)
                }.build()
            }
            is DiscoveryDocument.LegacyVersions -> loadLegacy(coreDocument)
            else -> throw KubeException.Decode("Unexpected document at /api")
        }
        current = index
        lastLoadMark = timeSource.markNow()
        return index
    }

    private suspend fun loadLegacy(core: DiscoveryDocument.LegacyVersions): DiscoveryIndex {
        val builder = DiscoveryIndexBuilder()
        for ((position, version) in core.versions.withIndex()) {
            addResourceList(builder, GroupVersion("", version), preferred = position == 0)
        }
        val groups = DiscoveryDocuments.parse(get("/apis", KubeMediaTypes.JSON))
        if (groups !is DiscoveryDocument.LegacyGroups) throw KubeException.Decode("/apis is not an APIGroupList")
        for (group in groups.groups) {
            val preferred = group.preferredVersion ?: group.versions.firstOrNull()
            val ordered = listOfNotNull(preferred) + group.versions.filter { it != preferred }
            for (version in ordered) addResourceList(builder, GroupVersion(group.name, version), preferred = version == preferred)
        }
        return builder.build()
    }

    private suspend fun addResourceList(builder: DiscoveryIndexBuilder, groupVersion: GroupVersion, preferred: Boolean) {
        try {
            val document = DiscoveryDocuments.parse(get(ResourcePaths.groupVersionRoot(groupVersion), KubeMediaTypes.JSON))
            if (document !is DiscoveryDocument.ResourceList || document.groupVersion != groupVersion) {
                builder.fail(groupVersion, "unexpected document")
                return
            }
            builder.add(document, preferred)
        } catch (e: KubeException) {
            if (e is KubeException.Unauthenticated) throw e
            builder.fail(groupVersion, e.message ?: e::class.simpleName.orEmpty())
        } catch (e: InvalidPathException) {
            builder.fail(groupVersion, "invalid group or version name")
        }
    }

    private suspend fun get(path: String, accept: String): JsonObject {
        val cached = documents[path]
        return when (val answer = fetcher.fetch(path, accept, cached?.etag)) {
            is DiscoveryFetch.Fetched -> {
                documents[path] = Cached(answer.document, answer.etag)
                answer.document
            }
            DiscoveryFetch.NotModified -> cached?.document ?: throw KubeException.Decode("304 for $path without a cached document")
        }
    }
}
