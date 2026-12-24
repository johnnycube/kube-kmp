package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Column definition of a server-side Table. */
public class TableColumn(
    /** Header, for example `Ready`. */
    public val name: String,
    /** OpenAPI type of the cells: `string`, `integer`, `number`, `boolean` or `date`. */
    public val type: String,
    /** OpenAPI format, for example `name` for the column that holds the object name. */
    public val format: String? = null,
    /** Description from the printer column definition. */
    public val description: String? = null,
    /** 0 is always shown. Higher values are shown only in wide layouts, as with `kubectl get -o wide`. */
    public val priority: Int = 0,
) {
    override fun equals(other: Any?): Boolean = other is TableColumn &&
        other.name == name &&
        other.type == type &&
        other.format == format &&
        other.description == description &&
        other.priority == priority

    override fun hashCode(): Int {
        var result = name.hashCode()
        result = 31 * result + type.hashCode()
        result = 31 * result + format.hashCode()
        result = 31 * result + description.hashCode()
        result = 31 * result + priority.hashCode()
        return result
    }

    override fun toString(): String = "TableColumn(name=$name, type=$type, format=$format, description=$description, priority=$priority)"
}

/**
 * One row of a Table. [obj] carries the object the row describes: its metadata with
 * `includeObject=Metadata`, the full object with `includeObject=Object`, nothing with `None`.
 */
public class TableRow(
    /**
     * The cells, in the order of the columns. One per column from a server that keeps to the API, but the server decides how
     * many it sends and the client does not correct it: read a cell with `getOrNull`.
     */
    public val cells: List<JsonElement>,
    /** The object of the row, if requested. */
    public val obj: KubeObject?,
) {
    /** Key of the row's object, or null without object or name. */
    public val key: ObjectKey? get() = obj?.key

    override fun equals(other: Any?): Boolean = other is TableRow && other.cells == cells && other.obj == obj

    override fun hashCode(): Int {
        var result = cells.hashCode()
        result = 31 * result + obj.hashCode()
        return result
    }

    override fun toString(): String = "TableRow(cells=$cells, obj=$obj)"
}

/**
 * The Table representation of a list (`meta.k8s.io/v1`).
 *
 * The server renders the same columns as `kubectl get`, including the printer columns of CRDs. This is how
 * generic lists work without any knowledge of the kind.
 *
 * Some aggregated APIs do not serve Tables and answer a Table request with a plain list. The client then
 * synthesizes a minimal table (name and age) and sets [serverRendered] to false, so a UI can say so.
 */
public class KubeTable(
    /** Column definitions. */
    public val columns: List<TableColumn>,
    /** Rows in server order. */
    public val rows: List<TableRow>,
    /** `metadata.resourceVersion` of the list, the version to start a watch from. */
    public val resourceVersion: String? = null,
    /** Token for the next page, or null on the last page. */
    public val continueToken: String? = null,
    /** Estimate of the items after this page, if the server sent one. */
    public val remainingItemCount: Long? = null,
    /** False when the server answered with a plain list and the table was synthesized. */
    public val serverRendered: Boolean = true,
) {
    override fun equals(other: Any?): Boolean = other is KubeTable &&
        other.columns == columns &&
        other.rows == rows &&
        other.resourceVersion == resourceVersion &&
        other.continueToken == continueToken &&
        other.remainingItemCount == remainingItemCount &&
        other.serverRendered == serverRendered

    override fun hashCode(): Int {
        var result = columns.hashCode()
        result = 31 * result + rows.hashCode()
        result = 31 * result + resourceVersion.hashCode()
        result = 31 * result + continueToken.hashCode()
        result = 31 * result + remainingItemCount.hashCode()
        result = 31 * result + serverRendered.hashCode()
        return result
    }

    override fun toString(): String = "KubeTable(columns=$columns, rows=$rows, resourceVersion=$resourceVersion, " +
        "continueToken=$continueToken, remainingItemCount=$remainingItemCount, serverRendered=$serverRendered)"

    public companion object {
        /**
         * Columns of a synthesized table: what kubectl prints for kinds without printer columns. One list for the whole
         * process, so it is read-only, also through a cast.
         */
        public val SYNTHESIZED_COLUMNS: List<TableColumn> = object : AbstractList<TableColumn>() {
            private val columns = listOf(
                TableColumn(name = "Name", type = "string", format = "name", description = "Name of the object"),
                TableColumn(name = "Age", type = "date", description = "creationTimestamp of the object"),
            )

            override val size: Int get() = columns.size

            override fun get(index: Int): TableColumn = columns[index]
        }

        /** True when [json] is a Table. */
        public fun isTable(json: JsonObject): Boolean = json.string("kind") == "Table"

        /** Reads a Table. Throws [KubeException.Decode] when [json] is not one. Never throws on missing fields. */
        public fun fromJson(json: JsonObject): KubeTable {
            if (!isTable(json)) throw KubeException.Decode("Expected a Table")
            val metadata = json.obj("metadata")
            return KubeTable(
                columns = columnsOf(json),
                rows = json.array("rows")?.mapNotNull { element ->
                    val row = element.asObjectOrNull() ?: return@mapNotNull null
                    TableRow(
                        cells = row.array("cells")?.toList() ?: emptyList(),
                        obj = row.obj("object")?.let { KubeObject(it) },
                    )
                } ?: emptyList(),
                resourceVersion = metadata?.string("resourceVersion")?.takeIf { it.isNotEmpty() },
                continueToken = metadata?.string("continue")?.takeIf { it.isNotEmpty() },
                remainingItemCount = metadata?.long("remainingItemCount"),
            )
        }

        /**
         * Reads the answer to a Table request: a Table, or a plain list (`items`) from a server that does not
         * render Tables, which becomes a synthesized table. Throws [KubeException.Decode] for anything else.
         */
        public fun fromTableOrList(json: JsonObject): KubeTable {
            if (isTable(json)) return fromJson(json)
            val items = json.array("items") ?: throw KubeException.Decode("Expected a Table or a list")
            val metadata = json.obj("metadata")
            return KubeTable(
                columns = SYNTHESIZED_COLUMNS,
                rows = items.mapNotNull { it.asObjectOrNull()?.let { item -> synthesizeRow(KubeObject(item)) } },
                resourceVersion = metadata?.string("resourceVersion")?.takeIf { it.isNotEmpty() },
                continueToken = metadata?.string("continue")?.takeIf { it.isNotEmpty() },
                remainingItemCount = metadata?.long("remainingItemCount"),
                serverRendered = false,
            )
        }

        /** The row a synthesized table shows for [obj]. */
        public fun synthesizeRow(obj: KubeObject): TableRow = TableRow(
            cells = listOf(JsonPrimitive(obj.name ?: ""), JsonPrimitive(obj.creationTimestamp ?: "")),
            obj = obj,
        )

        internal fun columnsOf(json: JsonObject): List<TableColumn> = json.array("columnDefinitions")?.mapNotNull { element ->
            val column = element.asObjectOrNull() ?: return@mapNotNull null
            TableColumn(
                name = column.string("name") ?: return@mapNotNull null,
                type = column.string("type") ?: "string",
                format = column.string("format")?.takeIf { it.isNotEmpty() },
                description = column.string("description")?.takeIf { it.isNotEmpty() },
                priority = column.int("priority") ?: 0,
            )
        } ?: emptyList()
    }
}

/**
 * One row event of a Table watch, with the columns in force when it arrived.
 *
 * The server sends column definitions only with the first event of a watch; the client carries them
 * forward, so every event has them.
 */
public class TableWatchEvent(
    /** Columns that apply to [event]. Empty only if the server never sent any. */
    public val columns: List<TableColumn>,
    /** The event. Row events carry the row; bookmarks carry the resource version. */
    public val event: WatchEvent<TableRow>,
    /** False when the server sent a plain object and the row was synthesized. */
    public val serverRendered: Boolean = true,
) {
    override fun equals(other: Any?): Boolean = other is TableWatchEvent &&
        other.columns == columns &&
        other.event == event &&
        other.serverRendered == serverRendered

    override fun hashCode(): Int {
        var result = columns.hashCode()
        result = 31 * result + event.hashCode()
        result = 31 * result + serverRendered.hashCode()
        return result
    }

    override fun toString(): String = "TableWatchEvent(columns=$columns, event=$event, serverRendered=$serverRendered)"
}

/**
 * Decodes the lines of a Table watch (`watch=true` with the Table Accept header). Stateful: it remembers
 * the column definitions of the first event. Use one decoder per watch connection.
 *
 * With [slim] true (the default, used for live lists with `includeObject=Object`), row objects lose
 * `managedFields` and the last-applied annotation on receipt; see [KubeObject.slimmed].
 */
@InternalKubeKmpApi
public class TableWatchDecoder(
    private val slim: Boolean = true,
    private val limits: JsonLimits = JsonLimits(),
    initialColumns: List<TableColumn> = emptyList(),
) {
    /** The columns currently in force. */
    public var columns: List<TableColumn> = initialColumns
        private set

    /**
     * Decodes one line into zero or more events. `ERROR` throws [KubeException.Api]; unknown types yield
     * nothing; a line that is not JSON, or exceeds the limits, throws [KubeException.Decode].
     */
    public fun decode(line: String): List<TableWatchEvent> {
        val frame = KubeJson.parse(line, limits, what = "watch frame") as? JsonObject ?: return emptyList()
        val type = frame.string("type")
        val payload = frame.obj("object") ?: return emptyList()
        return when (type) {
            "ADDED", "MODIFIED", "DELETED" -> rowEvents(type, payload)
            "BOOKMARK" -> bookmark(payload)
            "ERROR" -> throw KubeException.Api.fromWatchError(KubeStatus.fromJson(payload))
            else -> emptyList()
        }
    }

    private fun rowEvents(type: String, payload: JsonObject): List<TableWatchEvent> {
        if (!KubeTable.isTable(payload)) {
            val row = KubeTable.synthesizeRow(objectOf(payload))
            return listOf(TableWatchEvent(KubeTable.SYNTHESIZED_COLUMNS, wrap(type, row), serverRendered = false))
        }
        val newColumns = KubeTable.columnsOf(payload)
        if (newColumns.isNotEmpty()) columns = newColumns
        val rows = payload.array("rows") ?: return emptyList()
        return rows.mapNotNull { element ->
            val row = element.asObjectOrNull() ?: return@mapNotNull null
            val tableRow = TableRow(
                cells = row.array("cells")?.toList() ?: emptyList(),
                obj = row.obj("object")?.let { objectOf(it) },
            )
            TableWatchEvent(columns, wrap(type, tableRow))
        }
    }

    /**
     * A bookmark in Table form. The API server (seen on k3s 1.37) gives the Table a resource version of its own and
     * puts the bookmark object, with the `k8s.io/initial-events-end` annotation, in the first row; so the row wins,
     * and the end of the initial events counts when either carries it.
     */
    private fun bookmark(payload: JsonObject): List<TableWatchEvent> {
        val direct = (WatchEvents.bookmark(payload) as? WatchFrame.Event)?.event as? WatchEvent.Bookmark
        val inRow = if (KubeTable.isTable(payload)) {
            val rowObject = payload.array("rows")?.firstOrNull()?.asObjectOrNull()?.obj("object")
            (rowObject?.let(WatchEvents::bookmark) as? WatchFrame.Event)?.event as? WatchEvent.Bookmark
        } else {
            null
        }
        val event = inRow ?: direct ?: return emptyList()
        val end = direct?.initialEventsEnd == true || inRow?.initialEventsEnd == true
        return listOf(TableWatchEvent(columns, WatchEvent.Bookmark(event.resourceVersion, initialEventsEnd = end)))
    }

    private fun objectOf(json: JsonObject): KubeObject {
        val obj = KubeObject(json)
        return if (slim) obj.slimmed() else obj
    }

    private fun wrap(type: String, row: TableRow): WatchEvent<TableRow> = when (type) {
        "ADDED" -> WatchEvent.Added(row)
        "MODIFIED" -> WatchEvent.Modified(row)
        else -> WatchEvent.Deleted(row)
    }
}

/** Media types the client sends. Shared plumbing for the engines. */
@InternalKubeKmpApi
public object KubeMediaTypes {
    /** Plain JSON. */
    public const val JSON: String = "application/json"

    /** Accept header that asks for a Table and falls back to plain JSON, because not every aggregated API serves Tables. */
    public const val TABLE: String = "application/json;as=Table;v=v1;g=meta.k8s.io,application/json"

    /** Accept header for aggregated discovery (v2, then v2beta1), with the unaggregated form as fallback. */
    public const val AGGREGATED_DISCOVERY: String =
        "application/json;g=apidiscovery.k8s.io;v=v2;as=APIGroupDiscoveryList," +
            "application/json;g=apidiscovery.k8s.io;v=v2beta1;as=APIGroupDiscoveryList,application/json"
}
