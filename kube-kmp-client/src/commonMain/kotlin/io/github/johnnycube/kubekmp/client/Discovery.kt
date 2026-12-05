package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.array
import io.github.johnnycube.kubekmp.core.asObjectOrNull
import io.github.johnnycube.kubekmp.core.obj
import io.github.johnnycube.kubekmp.core.string
import io.github.johnnycube.kubekmp.core.stringList
import kotlinx.serialization.json.JsonObject

/** What discovery says about one resource of the cluster. */
public data class ApiResourceInfo(
    val resource: GroupVersionResource,
    val kind: String,
    val namespaced: Boolean,
    val verbs: Set<String>,
    val singularName: String = "",
    val shortNames: List<String> = emptyList(),
    val categories: List<String> = emptyList(),
    val subresources: Set<String> = emptySet(),
) {
    public fun supports(verb: String): Boolean = verb in verbs
}

/**
 * All resources of one cluster, with name resolution as kubectl does it.
 *
 * Kinds, short names, verbs and scope come from the server. Nothing is hard-coded, so
 * `hr`, `ks` or the short name of any CRD resolve as soon as the CRD is installed.
 */
public class DiscoveryIndex(resources: List<ApiResourceInfo>) {
    public val resources: List<ApiResourceInfo> = resources.toList()

    /**
     * Resolves what a user typed: plural (`deployments`), singular (`deployment`), kind
     * (`Deployment`), short name (`deploy`), or a qualified form (`deployments.apps`,
     * `deployments.v1.apps`). Matching ignores case. Earlier resources win ties, and
     * discovery lists the core group first, so `po` and `svc` behave as in kubectl.
     */
    public fun resolve(input: String): ApiResourceInfo? {
        val text = input.trim().lowercase()
        if (text.isEmpty()) return null
        val dot = text.indexOf('.')
        if (dot > 0) {
            val name = text.substring(0, dot)
            val qualifier = text.substring(dot + 1)
            resources.firstOrNull { matchesName(it, name) && matchesQualifier(it, qualifier) }?.let { return it }
        }
        return resources.firstOrNull { it.resource.resource == text }
            ?: resources.firstOrNull { it.singularName.lowercase() == text || it.kind.lowercase() == text }
            ?: resources.firstOrNull { info -> info.shortNames.any { it.lowercase() == text } }
    }

    /** All resources of a category such as `all`. */
    public fun category(name: String): List<ApiResourceInfo> {
        val text = name.trim().lowercase()
        return resources.filter { info -> info.categories.any { it.lowercase() == text } }
    }

    public fun find(resource: GroupVersionResource): ApiResourceInfo? = resources.firstOrNull { it.resource == resource }

    private fun matchesName(info: ApiResourceInfo, name: String): Boolean =
        info.resource.resource == name ||
            info.singularName.lowercase() == name ||
            info.kind.lowercase() == name ||
            info.shortNames.any { it.lowercase() == name }

    private fun matchesQualifier(info: ApiResourceInfo, qualifier: String): Boolean {
        val group = info.resource.group.lowercase()
        return qualifier == group || qualifier == "${info.resource.version.lowercase()}.$group"
    }

    public companion object {
        /** Accept header for aggregated discovery, with the unaggregated form as fallback. */
        public const val ACCEPT_AGGREGATED: String =
            "application/json;g=apidiscovery.k8s.io;v=v2;as=APIGroupDiscoveryList,application/json"

        /**
         * Builds the index from aggregated discovery documents. Pass the answer of `/api`
         * first and of `/apis` second. Only the first version of each group is indexed.
         * The server lists the preferred version first.
         */
        public fun fromAggregated(vararg documents: JsonObject): DiscoveryIndex {
            val result = mutableListOf<ApiResourceInfo>()
            for (document in documents) {
                val groups = document.array("items") ?: continue
                for (groupElement in groups) {
                    val group = groupElement.asObjectOrNull() ?: continue
                    val groupName = group.obj("metadata")?.string("name").orEmpty()
                    val version = group.array("versions")?.firstOrNull().asObjectOrNull() ?: continue
                    val versionName = version.string("version") ?: continue
                    val entries = version.array("resources") ?: continue
                    for (entryElement in entries) {
                        val entry = entryElement.asObjectOrNull() ?: continue
                        val name = entry.string("resource") ?: continue
                        val kind = entry.obj("responseKind")?.string("kind") ?: continue
                        result += ApiResourceInfo(
                            resource = GroupVersionResource(groupName, versionName, name),
                            kind = kind,
                            namespaced = entry.string("scope") == "Namespaced",
                            verbs = entry.stringList("verbs").toSet(),
                            singularName = entry.string("singularResource").orEmpty(),
                            shortNames = entry.stringList("shortNames"),
                            categories = entry.stringList("categories"),
                            subresources = entry.array("subresources")
                                ?.mapNotNull { it.asObjectOrNull()?.string("subresource") }
                                ?.toSet()
                                ?: emptySet(),
                        )
                    }
                }
            }
            return DiscoveryIndex(result)
        }
    }
}
