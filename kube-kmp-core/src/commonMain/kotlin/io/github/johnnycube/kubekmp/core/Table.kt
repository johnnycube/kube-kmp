package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Column definition of a server-side Table. */
public data class TableColumn(
    val name: String,
    val type: String,
    val format: String? = null,
    val description: String? = null,
    /** 0 is always shown. Higher values are shown only in wide layouts, as with `kubectl get -o wide`. */
    val priority: Int = 0,
)

/** One row of a Table. [obj] carries at least the metadata of the object the row describes. */
public data class TableRow(val cells: List<JsonElement>, val obj: KubeObject?)

/**
 * The Table representation of a list (`meta.k8s.io/v1`).
 *
 * The server renders the same columns as `kubectl get`, including the printer columns of
 * CRDs. This is how generic lists work without any knowledge of the kind.
 */
public data class KubeTable(
    val columns: List<TableColumn>,
    val rows: List<TableRow>,
    val resourceVersion: String? = null,
    val continueToken: String? = null,
) {
    public companion object {
        /**
         * Accept header that asks for a Table and falls back to plain JSON, because not
         * every aggregated API serves Tables.
         */
        public const val ACCEPT: String = "application/json;as=Table;v=v1;g=meta.k8s.io,application/json"

        public fun isTable(json: JsonObject): Boolean = json.string("kind") == "Table"

        public fun fromJson(json: JsonObject): KubeTable {
            require(isTable(json)) { "Not a Table: kind=${json.string("kind")}" }
            val columns = json.array("columnDefinitions")?.mapNotNull { element ->
                val column = element.asObjectOrNull() ?: return@mapNotNull null
                TableColumn(
                    name = column.string("name") ?: return@mapNotNull null,
                    type = column.string("type") ?: "string",
                    format = column.string("format")?.takeIf { it.isNotEmpty() },
                    description = column.string("description")?.takeIf { it.isNotEmpty() },
                    priority = column.int("priority") ?: 0,
                )
            } ?: emptyList()
            val rows = json.array("rows")?.mapNotNull { element ->
                val row = element.asObjectOrNull() ?: return@mapNotNull null
                TableRow(
                    cells = row.array("cells")?.toList() ?: emptyList(),
                    obj = row.obj("object")?.let(::KubeObject),
                )
            } ?: emptyList()
            val metadata = json.obj("metadata")
            return KubeTable(
                columns = columns,
                rows = rows,
                resourceVersion = metadata?.string("resourceVersion"),
                continueToken = metadata?.string("continue")?.takeIf { it.isNotEmpty() },
            )
        }
    }
}
