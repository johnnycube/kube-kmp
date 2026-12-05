package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.ListOptions
import io.github.johnnycube.kubekmp.core.WatchEvent
import kotlinx.coroutines.flow.Flow

/** One page of a list call. A non-null [continueToken] means more pages follow. */
public data class KubeList(
    val items: List<KubeObject>,
    val resourceVersion: String?,
    val continueToken: String?,
)

/** The patch flavours of the API server, each with its own content type. */
public sealed interface Patch {
    public val contentType: String
    public val body: String

    /** RFC 6902 operations. */
    public data class Json(override val body: String) : Patch {
        override val contentType: String get() = "application/json-patch+json"
    }

    /** RFC 7386. Works on every resource, including custom resources. */
    public data class Merge(override val body: String) : Patch {
        override val contentType: String get() = "application/merge-patch+json"
    }

    /** List-aware merge. Built-in kinds only. Custom resources reject it. */
    public data class StrategicMerge(override val body: String) : Patch {
        override val contentType: String get() = "application/strategic-merge-patch+json"
    }

    /** Server-side apply. [fieldManager] names this client in `managedFields`. */
    public data class Apply(
        override val body: String,
        val fieldManager: String,
        val force: Boolean = false,
    ) : Patch {
        override val contentType: String get() = "application/apply-patch+yaml"
    }
}

public enum class PropagationPolicy(public val value: String) {
    FOREGROUND("Foreground"),
    BACKGROUND("Background"),
    ORPHAN("Orphan"),
}

/**
 * The dynamic client for one cluster.
 *
 * Every call fails with [io.github.johnnycube.kubekmp.core.KubeApiException] when the
 * server answers with an error status. A null namespace means cluster scope for cluster
 * resources and all namespaces for list and watch on namespaced resources.
 *
 * The implementation on Ktor is task M1-2 of the backlog.
 */
public interface KubeClient {
    public suspend fun discovery(): DiscoveryIndex

    public suspend fun get(resource: GroupVersionResource, namespace: String?, name: String): KubeObject

    public suspend fun list(
        resource: GroupVersionResource,
        namespace: String? = null,
        options: ListOptions = ListOptions(),
    ): KubeList

    /** The same list as the server-side Table that `kubectl get` prints. */
    public suspend fun listTable(
        resource: GroupVersionResource,
        namespace: String? = null,
        options: ListOptions = ListOptions(),
    ): KubeTable

    /**
     * A cold flow of watch events. It completes when the server ends the watch and emits
     * [WatchEvent.Error] before that if the server reported a reason. Reconnecting and
     * listing again after `410 Gone` is the job of the informer on top.
     */
    public fun watch(
        resource: GroupVersionResource,
        namespace: String? = null,
        options: ListOptions = ListOptions(),
    ): Flow<WatchEvent>

    public suspend fun create(
        resource: GroupVersionResource,
        namespace: String?,
        obj: KubeObject,
        dryRun: Boolean = false,
    ): KubeObject

    public suspend fun patch(
        resource: GroupVersionResource,
        namespace: String?,
        name: String,
        patch: Patch,
        subresource: String? = null,
        dryRun: Boolean = false,
    ): KubeObject

    public suspend fun delete(
        resource: GroupVersionResource,
        namespace: String?,
        name: String,
        propagationPolicy: PropagationPolicy? = null,
        dryRun: Boolean = false,
    ): KubeStatus?
}
