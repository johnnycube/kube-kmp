package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersion
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeHandleImplementation
import io.github.johnnycube.kubekmp.core.KubeMediaTypes
import io.github.johnnycube.kubekmp.core.ResourcePaths
import io.github.johnnycube.kubekmp.core.TimeoutPhase
import io.github.johnnycube.kubekmp.core.TransportFailure
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlin.concurrent.Volatile
import kotlin.coroutines.cancellation.CancellationException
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
 * The discovery data of one cluster, cached. [DefaultDiscoveryCache] is the implementation, `KtorKubeClient.discoveryCache`
 * one that is wired to a client.
 *
 * Contract: [index] answers from the cache and loads on first use; [refresh] revalidates every document with
 * its ETag, so an unchanged cluster costs only 304 answers; [resolve] refreshes once when a name is not
 * found (a CRD installed since the last load), at most once per refresh-on-miss interval. Concurrent callers
 * share one load, also when it fails: a caller that waited for it gets its failure. A failure is not kept, the next call
 * loads again.
 *
 * Only kube-kmp implements this interface ([KubeHandleImplementation]): new members come in minor releases.
 */
@SubclassOptInRequired(KubeHandleImplementation::class)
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
 * legacy `APIVersions`, it walks the legacy documents, one request per group version. A group version the server cannot
 * answer for is recorded in [DiscoveryIndex.failedGroupVersions] instead of failing the whole index, a read timeout
 * included: a group can be served by an extension that hangs. A server that cannot be reached at all (`Unreachable`,
 * `ConnectionLost`, a connect timeout) and a refused login fail the load, and what was cached stays.
 *
 * At most 1,000 group versions are read; when the server lists more, the first one left out is recorded as failed.
 */
@OptIn(KubeHandleImplementation::class)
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

    /** The paths of the running load. */
    private val requested = HashSet<String>()

    /** The last load that failed; a new object each time, so that a caller sees whether one failed while it waited. */
    private class Failed(val error: Exception)

    @Volatile
    private var lastFailure: Failed? = null

    override suspend fun index(): DiscoveryIndex = shared { load -> current ?: load() }

    override suspend fun refresh(): DiscoveryIndex = shared { load -> load() }

    override suspend fun resolve(input: String): ApiResourceInfo? {
        index().resolve(input)?.let { return it }
        val refreshed = shared { load ->
            val mark = lastLoadMark
            if (mark != null && mark.elapsedNow() < refreshOnMissInterval) current else load()
        }
        return refreshed?.resolve(input)
    }

    /** Runs [block] alone. Its load fails at once when another caller's failed while this one waited for its turn. */
    private suspend fun <R> shared(block: suspend (load: suspend () -> DiscoveryIndex) -> R): R {
        val before = lastFailure
        return mutex.withLock {
            block {
                lastFailure?.takeIf { it !== before }?.let { throw it.error }
                try {
                    load()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastFailure = Failed(e)
                    throw e
                }
            }
        }
    }

    override suspend fun invalidate() {
        mutex.withLock { current = null }
    }

    private suspend fun load(): DiscoveryIndex {
        requested.clear()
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
        // Documents of groups that are gone. Only after a whole load: one that failed has not asked for everything.
        documents.keys.retainAll(requested)
        return index
    }

    private suspend fun loadLegacy(core: DiscoveryDocument.LegacyVersions): DiscoveryIndex {
        val builder = DiscoveryIndexBuilder()
        var room = MAX_GROUP_VERSIONS
        for ((position, version) in core.versions.withIndex()) {
            if (room-- <= 0) return builder.leaveOut(GroupVersion("", version))
            addResourceList(builder, GroupVersion("", version), preferred = position == 0)
        }
        val groups = DiscoveryDocuments.parse(get("/apis", KubeMediaTypes.JSON))
        if (groups !is DiscoveryDocument.LegacyGroups) throw KubeException.Decode("/apis is not an APIGroupList")
        for (group in groups.groups) {
            val preferred = group.preferredVersion ?: group.versions.firstOrNull()
            val ordered = listOfNotNull(preferred) + group.versions.filter { it != preferred }
            for (version in ordered) {
                if (room-- <= 0) return builder.leaveOut(GroupVersion(group.name, version))
                addResourceList(builder, GroupVersion(group.name, version), preferred = version == preferred)
            }
        }
        return builder.build()
    }

    private fun DiscoveryIndexBuilder.leaveOut(groupVersion: GroupVersion): DiscoveryIndex {
        fail(groupVersion, "not read, like all after it: the server lists more than $MAX_GROUP_VERSIONS group versions")
        return build()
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
            if (e is KubeException.Unauthenticated || isUnreachable(e)) throw e
            builder.fail(groupVersion, e.message ?: e::class.simpleName.orEmpty())
        } catch (e: InvalidPathException) {
            builder.fail(groupVersion, "invalid group or version name")
        }
    }

    /** The server is not there, as opposed to one group of it that does not answer. */
    private fun isUnreachable(error: KubeException): Boolean = when (val failure = (error as? KubeException.Transport)?.failure) {
        TransportFailure.Unreachable, TransportFailure.ConnectionLost -> true
        is TransportFailure.Timeout -> failure.phase == TimeoutPhase.CONNECT
        else -> false
    }

    private suspend fun get(path: String, accept: String): JsonObject {
        requested += path
        val cached = documents[path]
        // A server's ETag that no header can carry back is as good as none.
        return when (val answer = fetcher.fetch(path, accept, cached?.etag?.takeIf(::isHeaderValue))) {
            is DiscoveryFetch.Fetched -> {
                documents[path] = Cached(answer.document, answer.etag)
                answer.document
            }
            DiscoveryFetch.NotModified -> cached?.document ?: throw KubeException.Decode("304 for $path without a cached document")
        }
    }

    private fun isHeaderValue(etag: String): Boolean = etag.isNotEmpty() && etag.all { it == '\t' || it in ' '..'~' }

    private companion object {
        /** Group versions of legacy discovery read in one load. Large clusters serve a few hundred. */
        const val MAX_GROUP_VERSIONS = 1_000
    }
}
