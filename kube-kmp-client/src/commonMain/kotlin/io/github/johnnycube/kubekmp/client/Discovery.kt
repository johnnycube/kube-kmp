package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersion
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InternalKubeKmpApi
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.array
import io.github.johnnycube.kubekmp.core.asObjectOrNull
import io.github.johnnycube.kubekmp.core.boolean
import io.github.johnnycube.kubekmp.core.obj
import io.github.johnnycube.kubekmp.core.string
import io.github.johnnycube.kubekmp.core.stringList
import kotlinx.serialization.json.JsonObject

/** A subresource as discovery reports it, for example `pods/log` with verb `get`. */
public class ApiSubresource(
    /** Name, for example `log`, `exec`, `scale`, `status`. */
    public val name: String,
    /** Verbs the subresource supports. Empty when the server did not say (older aggregated discovery). */
    public val verbs: Set<String> = emptySet(),
    /** Kind of the subresource's body, for example `Scale`, if reported. */
    public val kind: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is ApiSubresource && other.name == name && other.verbs == verbs && other.kind == kind

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + verbs.hashCode()
        result = 31 * result + kind.hashCode()
        return result
    }

    override fun toString(): String = "ApiSubresource(name=$name, verbs=$verbs, kind=$kind)"
}

/** What discovery says about one resource in one version. */
public class ApiResourceInfo(
    /** The resource and its scope, with validated path segments. */
    public val ref: ResourceRef,
    /** Kind of the objects. */
    public val kind: String,
    /** Verbs, for example `get`, `list`, `watch`, `delete`. */
    public val verbs: Set<String>,
    /** Singular name, for example `deployment`. Empty if the server sent none. */
    public val singularName: String = "",
    /** Short names, for example `deploy`. */
    public val shortNames: List<String> = emptyList(),
    /** Categories, for example `all`. */
    public val categories: List<String> = emptyList(),
    /** Subresources with their verbs. */
    public val subresources: List<ApiSubresource> = emptyList(),
    /** True for the preferred version of the group. Name resolution only considers preferred versions. */
    public val preferred: Boolean = true,
) {
    /** Group, version and plural name. */
    public val resource: GroupVersionResource get() = ref.resource

    /** True for namespaced resources. */
    public val namespaced: Boolean get() = ref.namespaced

    /** True if the resource supports [verb]. */
    public fun supports(verb: String): Boolean = verb in verbs

    /** The subresource called [name], or null. */
    public fun subresource(name: String): ApiSubresource? = subresources.firstOrNull { it.name == name }

    /** The same resource with [preferred]. */
    internal fun withPreferred(preferred: Boolean): ApiResourceInfo =
        ApiResourceInfo(ref, kind, verbs, singularName, shortNames, categories, subresources, preferred)

    override fun equals(other: Any?): Boolean = other is ApiResourceInfo &&
        other.ref == ref &&
        other.kind == kind &&
        other.verbs == verbs &&
        other.singularName == singularName &&
        other.shortNames == shortNames &&
        other.categories == categories &&
        other.subresources == subresources &&
        other.preferred == preferred

    override fun hashCode(): Int {
        var result = ref.hashCode()
        result = 31 * result + kind.hashCode()
        result = 31 * result + verbs.hashCode()
        result = 31 * result + singularName.hashCode()
        result = 31 * result + shortNames.hashCode()
        result = 31 * result + categories.hashCode()
        result = 31 * result + subresources.hashCode()
        result = 31 * result + preferred.hashCode()
        return result
    }

    override fun toString(): String = "ApiResourceInfo(ref=$ref, kind=$kind, verbs=$verbs, singularName=$singularName, " +
        "shortNames=$shortNames, categories=$categories, subresources=$subresources, preferred=$preferred)"
}

/**
 * All resources of one cluster in all served versions, with name resolution as kubectl does it.
 *
 * Kinds, short names, verbs and scope come from the server. Nothing is hard-coded, so `hr`, `ks` or the
 * short name of any CRD resolve as soon as the CRD is installed.
 *
 * Resources are kept in priority order: the core group first, then the groups in the order the server
 * lists them, and inside a group the preferred version first.
 */
public class DiscoveryIndex(
    resources: List<ApiResourceInfo>,
    /** Group versions whose discovery data the server marked stale (aggregated discovery `freshness: Stale`). */
    public val staleGroupVersions: Set<GroupVersion> = emptySet(),
    /** Group versions that could not be discovered, with the reason. Their resources are missing. */
    public val failedGroupVersions: Map<GroupVersion, String> = emptyMap(),
    /** Number of entries skipped because their names were not valid path segments. */
    public val rejectedEntries: Int = 0,
) {
    /** Every resource in every version, in priority order. */
    public val resources: List<ApiResourceInfo> = resources.sortedBy { if (it.resource.group.isEmpty()) 0 else 1 }

    /** Resources of preferred versions only, in priority order. */
    public val preferredResources: List<ApiResourceInfo> = this.resources.filter { it.preferred }

    /** True when no group version failed or is stale. */
    public val isComplete: Boolean get() = staleGroupVersions.isEmpty() && failedGroupVersions.isEmpty()

    /** The best match for what a user typed, or null. The first element of [resolveAll]. */
    public fun resolve(input: String): ApiResourceInfo? = resolveAll(input).firstOrNull()

    /**
     * Every resource that matches what a user typed, best first, so a UI can show ambiguity.
     *
     * Accepted forms: short name (`deploy`), plural (`deployments`), singular (`deployment`), kind
     * (`Deployment`), and the qualified forms `deployments.apps` and `deployments.v1.apps`. Matching ignores
     * case. A full name comes before a short one, as in kubectl, so a CRD cannot take over `pods` with a short name:
     * plurals, then singulars, then short names, then kinds; within one form the core group wins, then the server's
     * group order. Unqualified input considers preferred versions only; the `name.version.group` form selects any
     * served version.
     */
    public fun resolveAll(input: String): List<ApiResourceInfo> {
        val text = input.trim().lowercase()
        if (text.isEmpty()) return emptyList()
        val dot = text.indexOf('.')
        if (dot > 0) {
            val name = text.substring(0, dot)
            val qualifier = text.substring(dot + 1)
            // Short names and singulars are often declared on the preferred version only; they name every version.
            val qualified = resources.filter { info ->
                matchesQualifier(info, qualifier) &&
                    versionsOf(info.resource.group, info.resource.resource).any { matchesAnyName(it, name) }
            }
            if (qualified.isNotEmpty()) return qualified.sortedBy { nameRank(it, name) }
        }
        val result = LinkedHashSet<ApiResourceInfo>()
        preferredResources.filterTo(result) { it.resource.resource.lowercase() == text }
        preferredResources.filterTo(result) { it.singularName.lowercase() == text }
        preferredResources.filterTo(result) { info -> info.shortNames.any { it.lowercase() == text } }
        preferredResources.filterTo(result) { it.kind.lowercase() == text }
        return result.toList()
    }

    /** All preferred resources of a category such as `all`. */
    public fun category(name: String): List<ApiResourceInfo> {
        val text = name.trim().lowercase()
        return preferredResources.filter { info -> info.categories.any { it.lowercase() == text } }
    }

    /** The resource with exactly this group, version and name, or null. */
    public fun find(resource: GroupVersionResource): ApiResourceInfo? = resources.firstOrNull { it.resource == resource }

    /** Every served version of the resource with this group and plural, preferred first. */
    public fun versionsOf(group: String, resource: String): List<ApiResourceInfo> =
        resources.filter { it.resource.group == group && it.resource.resource == resource }

    private fun matchesAnyName(info: ApiResourceInfo, name: String): Boolean =
        info.shortNames.any { it.lowercase() == name } ||
            info.resource.resource.lowercase() == name ||
            info.singularName.lowercase() == name ||
            info.kind.lowercase() == name

    private fun nameRank(info: ApiResourceInfo, name: String): Int {
        val names = versionsOf(info.resource.group, info.resource.resource)
        val rank = when {
            info.resource.resource.lowercase() == name -> 0
            names.any { it.singularName.lowercase() == name } -> 1
            names.any { version -> version.shortNames.any { it.lowercase() == name } } -> 2
            else -> 3
        }
        return rank * 2 + if (info.preferred) 0 else 1
    }

    private fun matchesQualifier(info: ApiResourceInfo, qualifier: String): Boolean {
        val group = info.resource.group.lowercase()
        if (qualifier == group) return info.preferred
        return qualifier == "${info.resource.version.lowercase()}.$group"
    }

    public companion object {
        /**
         * Builds the index from aggregated discovery documents: the answer of `/api` first, then of `/apis`.
         * Throws [KubeException.Decode] when a document is not aggregated discovery.
         */
        public fun fromAggregated(vararg documents: JsonObject): DiscoveryIndex {
            val builder = DiscoveryIndexBuilder()
            for (document in documents) {
                val parsed = DiscoveryDocuments.parse(document)
                if (parsed !is DiscoveryDocument.Aggregated) throw KubeException.Decode("Expected aggregated discovery")
                builder.add(parsed)
            }
            return builder.build()
        }
    }
}

/** A group of the legacy `APIGroupList`. */
@InternalKubeKmpApi
public class LegacyApiGroup(
    /** Group name. */
    public val name: String,
    /** Served versions, in server order. */
    public val versions: List<String>,
    /** The preferred version. */
    public val preferredVersion: String?,
) {
    override fun equals(other: Any?): Boolean = other is LegacyApiGroup &&
        other.name == name &&
        other.versions == versions &&
        other.preferredVersion == preferredVersion

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + versions.hashCode()
        result = 31 * result + preferredVersion.hashCode()
        return result
    }

    override fun toString(): String = "LegacyApiGroup(name=$name, versions=$versions, preferredVersion=$preferredVersion)"
}

/** The discovery document shapes the client understands. Anything else fails loudly. */
@InternalKubeKmpApi
public sealed interface DiscoveryDocument {
    /** `APIGroupDiscoveryList` (`apidiscovery.k8s.io/v2` or `v2beta1`): all resources of `/api` or `/apis` in one answer. */
    public class Aggregated(
        /** Resources of all versions, preferred marked. */
        public val resources: List<ApiResourceInfo>,
        /** Group versions the server marked stale. */
        public val stale: Set<GroupVersion>,
        /** Entries skipped because of invalid names. */
        public val rejected: Int,
    ) : DiscoveryDocument {
        override fun equals(other: Any?): Boolean = other is Aggregated &&
            other.resources == resources &&
            other.stale == stale &&
            other.rejected == rejected

        override fun hashCode(): Int {
            var result = resources.hashCode()
            result = 31 * result + stale.hashCode()
            result = 31 * result + rejected.hashCode()
            return result
        }

        override fun toString(): String = "Aggregated(resources=$resources, stale=$stale, rejected=$rejected)"
    }

    /** Legacy `APIVersions`, the answer of `/api`: the core versions. */
    public class LegacyVersions(public val versions: List<String>) : DiscoveryDocument {
        override fun equals(other: Any?): Boolean = other is LegacyVersions && other.versions == versions

        override fun hashCode(): Int = versions.hashCode()

        override fun toString(): String = "LegacyVersions(versions=$versions)"
    }

    /** Legacy `APIGroupList`, the answer of `/apis`. */
    public class LegacyGroups(public val groups: List<LegacyApiGroup>) : DiscoveryDocument {
        override fun equals(other: Any?): Boolean = other is LegacyGroups && other.groups == groups

        override fun hashCode(): Int = groups.hashCode()

        override fun toString(): String = "LegacyGroups(groups=$groups)"
    }

    /** Legacy `APIResourceList`, the answer of `/api/v1` or `/apis/<group>/<version>`. */
    public class ResourceList(
        /** The group version of the list. */
        public val groupVersion: GroupVersion,
        /** Resources with subresources attached; [ApiResourceInfo.preferred] is decided by the caller. */
        public val resources: List<ApiResourceInfo>,
        /** Entries skipped because of invalid names. */
        public val rejected: Int,
    ) : DiscoveryDocument {
        override fun equals(other: Any?): Boolean = other is ResourceList &&
            other.groupVersion == groupVersion &&
            other.resources == resources &&
            other.rejected == rejected

        override fun hashCode(): Int {
            var result = groupVersion.hashCode()
            result = 31 * result + resources.hashCode()
            result = 31 * result + rejected.hashCode()
            return result
        }

        override fun toString(): String = "ResourceList(groupVersion=$groupVersion, resources=$resources, rejected=$rejected)"
    }
}

/** Parses discovery documents of either generation. */
@InternalKubeKmpApi
public object DiscoveryDocuments {
    /**
     * Detects the document kind and parses it. Throws [KubeException.Decode] for an unknown shape: a
     * silently empty index would hide every resource of the cluster. Inside a known shape, malformed entries
     * are skipped.
     */
    public fun parse(json: JsonObject): DiscoveryDocument {
        val kind = json.string("kind")
        return when {
            kind == "APIGroupDiscoveryList" -> parseAggregated(json)
            kind == "APIVersions" -> DiscoveryDocument.LegacyVersions(json.stringList("versions"))
            kind == "APIGroupList" -> parseGroupList(json)
            kind == "APIResourceList" || (kind == null && json.string("groupVersion") != null) -> parseResourceList(json)
            else -> throw KubeException.Decode("Unknown discovery document kind: ${kind?.take(64) ?: "none"}")
        }
    }

    private fun parseAggregated(json: JsonObject): DiscoveryDocument.Aggregated {
        val resources = ArrayList<ApiResourceInfo>()
        val stale = LinkedHashSet<GroupVersion>()
        var rejected = 0
        for (groupElement in json.array("items") ?: throw KubeException.Decode("Aggregated discovery without items")) {
            val group = groupElement.asObjectOrNull() ?: continue
            val groupName = group.obj("metadata")?.string("name").orEmpty()
            val versions = group.array("versions") ?: continue
            for ((index, versionElement) in versions.withIndex()) {
                val version = versionElement.asObjectOrNull() ?: continue
                val versionName = version.string("version") ?: continue
                if (version.string("freshness") == "Stale") stale += GroupVersion(groupName, versionName)
                for (entryElement in version.array("resources") ?: continue) {
                    val entry = entryElement.asObjectOrNull() ?: continue
                    val info = aggregatedEntry(entry, groupName, versionName, preferred = index == 0)
                    if (info == null) rejected++ else resources += info
                }
            }
        }
        return DiscoveryDocument.Aggregated(resources, stale, rejected)
    }

    private fun aggregatedEntry(entry: JsonObject, group: String, version: String, preferred: Boolean): ApiResourceInfo? {
        val name = entry.string("resource") ?: return null
        val kind = entry.obj("responseKind")?.string("kind") ?: return null
        val ref = refOrNull(GroupVersionResource(group, version, name), entry.string("scope") == "Namespaced") ?: return null
        return ApiResourceInfo(
            ref = ref,
            kind = kind,
            verbs = entry.stringList("verbs").toSet(),
            singularName = entry.string("singularResource").orEmpty(),
            shortNames = entry.stringList("shortNames"),
            categories = entry.stringList("categories"),
            subresources = entry.array("subresources")?.mapNotNull { element ->
                val sub = element.asObjectOrNull() ?: return@mapNotNull null
                ApiSubresource(
                    name = sub.string("subresource") ?: return@mapNotNull null,
                    verbs = sub.stringList("verbs").toSet(),
                    kind = sub.obj("responseKind")?.string("kind"),
                )
            } ?: emptyList(),
            preferred = preferred,
        )
    }

    private fun parseGroupList(json: JsonObject): DiscoveryDocument.LegacyGroups {
        val groups = json.array("groups")?.mapNotNull { element ->
            val group = element.asObjectOrNull() ?: return@mapNotNull null
            LegacyApiGroup(
                name = group.string("name") ?: return@mapNotNull null,
                versions = group.array("versions")?.mapNotNull { it.asObjectOrNull()?.string("version") } ?: emptyList(),
                preferredVersion = group.obj("preferredVersion")?.string("version"),
            )
        } ?: throw KubeException.Decode("APIGroupList without groups")
        return DiscoveryDocument.LegacyGroups(groups)
    }

    private fun parseResourceList(json: JsonObject): DiscoveryDocument.ResourceList {
        val groupVersion = json.string("groupVersion")?.let { GroupVersion.parseOrNull(it) }
            ?: throw KubeException.Decode("APIResourceList without a valid groupVersion")
        val entries = json.array("resources")?.mapNotNull { it.asObjectOrNull() } ?: emptyList()
        val subresources = HashMap<String, MutableList<ApiSubresource>>()
        for (entry in entries) {
            val name = entry.string("name") ?: continue
            val slash = name.indexOf('/')
            if (slash <= 0) continue
            subresources.getOrPut(name.substring(0, slash)) { ArrayList() } += ApiSubresource(
                name = name.substring(slash + 1),
                verbs = entry.stringList("verbs").toSet(),
                kind = entry.string("kind"),
            )
        }
        var rejected = 0
        val resources = entries.mapNotNull { entry ->
            val name = entry.string("name") ?: return@mapNotNull null
            if ('/' in name) return@mapNotNull null
            val kind = entry.string("kind")
            val gvr = GroupVersionResource(groupVersion.group, groupVersion.version, name)
            val ref = refOrNull(gvr, entry.boolean("namespaced") == true)
            if (ref == null || kind == null) {
                rejected++
                return@mapNotNull null
            }
            ApiResourceInfo(
                ref = ref,
                kind = kind,
                verbs = entry.stringList("verbs").toSet(),
                singularName = entry.string("singularName").orEmpty(),
                shortNames = entry.stringList("shortNames"),
                categories = entry.stringList("categories"),
                subresources = subresources[name].orEmpty(),
            )
        }
        return DiscoveryDocument.ResourceList(groupVersion, resources, rejected)
    }

    private fun refOrNull(resource: GroupVersionResource, namespaced: Boolean): ResourceRef? = try {
        ResourceRef(resource, namespaced)
    } catch (e: InvalidPathException) {
        null
    }
}

/** Collects documents into a [DiscoveryIndex]. Used by [DefaultDiscoveryCache] and [DiscoveryIndex.fromAggregated]. */
internal class DiscoveryIndexBuilder {
    private val resources = ArrayList<ApiResourceInfo>()
    private val stale = LinkedHashSet<GroupVersion>()
    private val failed = LinkedHashMap<GroupVersion, String>()
    private var rejected = 0

    fun add(document: DiscoveryDocument.Aggregated) {
        resources += document.resources
        stale += document.stale
        rejected += document.rejected
    }

    fun add(document: DiscoveryDocument.ResourceList, preferred: Boolean) {
        resources += document.resources.map { it.withPreferred(preferred) }
        rejected += document.rejected
    }

    fun fail(groupVersion: GroupVersion, reason: String) {
        failed[groupVersion] = reason
    }

    fun build(): DiscoveryIndex = DiscoveryIndex(resources, stale, failed, rejected)
}
