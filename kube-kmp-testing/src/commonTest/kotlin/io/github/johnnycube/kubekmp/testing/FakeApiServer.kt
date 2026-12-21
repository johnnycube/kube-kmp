package io.github.johnnycube.kubekmp.testing

import io.github.johnnycube.kubekmp.client.CreateOptions
import io.github.johnnycube.kubekmp.client.DeleteOptions
import io.github.johnnycube.kubekmp.client.DeleteResult
import io.github.johnnycube.kubekmp.client.FieldValidation
import io.github.johnnycube.kubekmp.client.GetOptions
import io.github.johnnycube.kubekmp.client.IncludeObject
import io.github.johnnycube.kubekmp.client.KubeList
import io.github.johnnycube.kubekmp.client.ListOptions
import io.github.johnnycube.kubekmp.client.LogOptions
import io.github.johnnycube.kubekmp.client.LogUnavailableReason
import io.github.johnnycube.kubekmp.client.Patch
import io.github.johnnycube.kubekmp.client.PatchOptions
import io.github.johnnycube.kubekmp.client.Preconditions
import io.github.johnnycube.kubekmp.client.PropagationPolicy
import io.github.johnnycube.kubekmp.client.RawGet
import io.github.johnnycube.kubekmp.client.TableOptions
import io.github.johnnycube.kubekmp.client.UpdateOptions
import io.github.johnnycube.kubekmp.client.WatchOptions
import io.github.johnnycube.kubekmp.client.WriteOptions
import io.github.johnnycube.kubekmp.client.logUnavailableReason
import io.github.johnnycube.kubekmp.client.writer
import io.github.johnnycube.kubekmp.core.CollectionRef
import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeJson
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.KubeStatus
import io.github.johnnycube.kubekmp.core.KubeTable
import io.github.johnnycube.kubekmp.core.ObjectRef
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.TableColumn
import io.github.johnnycube.kubekmp.core.TableRow
import io.github.johnnycube.kubekmp.core.TableWatchEvent
import io.github.johnnycube.kubekmp.core.WatchEvent
import io.github.johnnycube.kubekmp.core.WatchEvents
import io.github.johnnycube.kubekmp.core.long
import io.github.johnnycube.kubekmp.core.obj
import io.github.johnnycube.kubekmp.core.string
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockEngineConfig
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Instant

/**
 * An API server on Ktor's MockEngine whose state and semantics are those of a [FakeKubeClient]: each HTTP
 * request is decoded the way the API server reads it, executed on [backing], and the result encoded the way
 * the API server answers. Running the same scenarios against `KtorKubeClient` over this server and against
 * [backing] directly proves the two clients behave alike and the fake stays faithful to the wire protocol.
 *
 * Watches are the fake's watches: `backing.awaitWatch()` returns the watch the HTTP client opened, and what the
 * test sends there is written to the response stream as watch lines. An `ERROR` frame is written for
 * `sendError`, and the stream ends with `close`. When the HTTP client stops reading, the response channel is
 * cancelled and the fake's watch ends, as a dropped connection would.
 */
internal class FakeApiServer(
    private val backing: FakeKubeClient,
    private val scope: TestScope,
    private val namespacedResources: Set<String>,
) {
    val engine = MockEngine(
        MockEngineConfig().apply {
            dispatcher = StandardTestDispatcher(scope.testScheduler)
            addHandler { request -> handle(request) }
        },
    )

    private suspend fun MockRequestHandleScope.handle(request: HttpRequestData): HttpResponseData {
        val segments = request.url.rawSegments.filter { it.isNotEmpty() }
        val query = request.url.parameters
        val table = request.headers["Accept"].orEmpty().contains("as=Table")
        val body = request.body.toByteArray().decodeToString()
        return try {
            when {
                segments == listOf("version") -> json(versionJson())
                segments.firstOrNull() == "api" || segments.firstOrNull() == "apis" -> resource(request, segments, query, table, body)
                else -> {
                    val raw = backing.getRaw(RawGet.of(segments, accept = request.headers["Accept"] ?: "*/*"))
                    val contentType = raw.contentType ?: "application/octet-stream"
                    respond(raw.body, HttpStatusCode.fromValue(raw.status), headersOf("Content-Type", contentType))
                }
            }
        } catch (e: KubeException.Api) {
            json(statusJson(e.status).toString(), e.status.code)
        }
    }

    private suspend fun MockRequestHandleScope.resource(
        request: HttpRequestData,
        segments: List<String>,
        query: Parameters,
        table: Boolean,
        body: String,
    ): HttpResponseData {
        val (group, version, rest) = if (segments[0] == "api") {
            Triple("", segments[1], segments.drop(2))
        } else {
            Triple(segments[1], segments[2], segments.drop(3))
        }
        val namespaced = rest.size >= 3 && rest[0] == "namespaces"
        val namespace = if (namespaced) rest[1] else null
        val tail = if (namespaced) rest.drop(2) else rest
        val resource = ResourceRef(GroupVersionResource(group, version, tail[0]), namespaced = tail[0] in namespacedResources)
        val name = tail.getOrNull(1)
        val collection: CollectionRef = when {
            namespace != null -> resource.inNamespace(namespace)
            resource.namespaced -> resource.allNamespaces()
            else -> resource.clusterWide()
        }
        val method = request.method.value
        if (name == null) {
            return when (method) {
                "GET" -> when {
                    query["watch"] == "true" -> watch(collection, watchOptions(query), table, query)
                    table -> json(tableJson(backing.listTable(collection, listOptions(query), tableOptions(query))))
                    else -> json(listJson(backing.list(collection, listOptions(query))))
                }
                "POST" -> {
                    val created = backing.writer().create(collection, KubeObject.parse(body), CreateOptions(writeOptions(query)))
                    json(created.raw.toString(), CREATED)
                }
                "DELETE" -> json(listJson(backing.deleteCollectionAsServed(collection, listOptions(query), deleteOptions(body, query))))
                else -> json("""{"kind":"Status","code":405}""", METHOD_NOT_ALLOWED)
            }
        }
        if (tail.getOrNull(2) == "log" && method == "GET") return log(resource.obj(name, namespace), query)
        val target = resource.obj(name, namespace).let { ref -> tail.getOrNull(2)?.let { ref.subresource(it) } ?: ref }
        return when (method) {
            "GET" -> json(backing.get(target, GetOptions(query["resourceVersion"])).raw.toString())
            "PUT" -> json(backing.writer().update(target, KubeObject.parse(body), UpdateOptions(writeOptions(query))).raw.toString())
            "PATCH" -> {
                val patch = patchOf(request, query, body)
                // Apply names its manager in the patch; the fake's request builder adds it to the query again.
                val write = writeOptions(query)
                val apply = WriteOptions(write.dryRun, fieldManager = null, write.fieldValidation)
                val options = PatchOptions(if (patch is Patch.Apply) apply else write)
                json(backing.writer().patch(target, patch, options).raw.toString())
            }
            "DELETE" -> when (val result = backing.writer().delete(target, deleteOptions(body, query))) {
                is DeleteResult.Deleted -> json(statusJson(result.status).toString())
                is DeleteResult.Object -> json(result.obj.raw.toString())
            }
            else -> json("""{"kind":"Status","code":405}""", METHOD_NOT_ALLOWED)
        }
    }

    private fun MockRequestHandleScope.watch(
        collection: CollectionRef,
        options: WatchOptions,
        table: Boolean,
        query: Parameters,
    ): HttpResponseData {
        val channel = ByteChannel(autoFlush = true)
        val lines: Flow<String> = if (table) {
            backing.watchTable(collection, options, tableOptions(query)).let { flow -> mapLines(flow) { tableEventJson(it) } }
        } else {
            backing.watch(collection, options).let { flow -> mapLines(flow) { watchEventJson(it) } }
        }
        scope.backgroundScope.launch {
            try {
                lines.collect { line -> channel.writeStringUtf8(line + "\n") }
                channel.flushAndClose()
            } catch (e: KubeException.Api) {
                // What the API server does for an expired resource version and similar: an ERROR frame, then the end.
                channel.writeStringUtf8("""{"type":"ERROR","object":${statusJson(e.status)}}""" + "\n")
                channel.flushAndClose()
            } catch (e: CancellationException) {
                channel.cancel(e)
                throw e
            } catch (e: Exception) {
                // Any other failure of the fake's watch, or the client hung up: the connection breaks.
                channel.cancel(e)
            }
        }
        return respond(channel, HttpStatusCode.OK, headersOf("Content-Type", "application/json"))
    }

    /**
     * The log subresource: errors of the fake's script answer with their status before anything is streamed; then
     * each line is written as the kubelet does, with the RFC 3339 timestamp in front when there is one. A stream that
     * fails with the kubelet's error (`FakeLogErrors.logNotRetrievable`) ends with its text and no line break, as the
     * kubelet ends a started answer; any other failure of the fake's stream breaks the connection.
     */
    private fun MockRequestHandleScope.log(pod: ObjectRef, query: Parameters): HttpResponseData {
        val options = LogOptions(
            container = query["container"],
            follow = query["follow"] == "true",
            previous = query["previous"] == "true",
            tailLines = query["tailLines"]?.toLong(),
            sinceSeconds = query["sinceSeconds"]?.toLong(),
            sinceTime = query["sinceTime"]?.let { Instant.parse(it) },
            timestamps = query["timestamps"] == "true",
            limitBytes = query["limitBytes"]?.toLong(),
        )
        val lines = try {
            backing.openLog(pod, options)
        } catch (e: KubeException.Api) {
            // The kubelet's error is a 200 whose whole body is its text.
            if (e.logUnavailableReason != LogUnavailableReason.LOG_NOT_RETRIEVABLE) throw e
            return respond(e.status.message.orEmpty(), HttpStatusCode.OK, headersOf("Content-Type", "text/plain"))
        }
        val channel = ByteChannel(autoFlush = true)
        scope.backgroundScope.launch {
            try {
                lines.collect { line -> channel.writeStringUtf8((line.timestamp?.let { "$it " } ?: "") + line.text + "\n") }
                channel.flushAndClose()
            } catch (e: CancellationException) {
                channel.cancel(e)
                throw e
            } catch (e: KubeException.Api) {
                if (e.logUnavailableReason == LogUnavailableReason.LOG_NOT_RETRIEVABLE) {
                    channel.writeStringUtf8(e.status.message.orEmpty())
                    channel.flushAndClose()
                } else {
                    channel.cancel(e)
                }
            } catch (e: Exception) {
                channel.cancel(e)
            }
        }
        return respond(channel, HttpStatusCode.OK, headersOf("Content-Type", "text/plain"))
    }

    private fun <E> mapLines(flow: Flow<E>, encode: (E) -> String): Flow<String> = flow.map(encode)

    private fun MockRequestHandleScope.json(body: String, status: Int = OK): HttpResponseData =
        respond(body, HttpStatusCode.fromValue(status), headersOf("Content-Type", "application/json"))

    private suspend fun versionJson(): String = backing.serverVersion().let {
        buildJsonObject {
            put("major", it.major)
            put("minor", it.minor)
            put("gitVersion", it.gitVersion)
            it.platform?.let { platform -> put("platform", platform) }
        }.toString()
    }

    private fun listOptions(query: Parameters) = ListOptions(
        labelSelector = query["labelSelector"],
        fieldSelector = query["fieldSelector"],
        limit = query["limit"]?.toInt(),
        continueToken = query["continue"],
        resourceVersion = query["resourceVersion"],
        timeoutSeconds = query["timeoutSeconds"]?.toInt(),
    )

    private fun watchOptions(query: Parameters) = WatchOptions(
        labelSelector = query["labelSelector"],
        fieldSelector = query["fieldSelector"],
        resourceVersion = query["resourceVersion"],
        allowWatchBookmarks = query["allowWatchBookmarks"] == "true",
        timeoutSeconds = query["timeoutSeconds"]?.toInt(),
    )

    private fun tableOptions(query: Parameters) =
        TableOptions(IncludeObject.entries.firstOrNull { it.value == query["includeObject"] } ?: IncludeObject.METADATA)

    private fun writeOptions(query: Parameters) = WriteOptions(
        dryRun = query["dryRun"] == "All",
        fieldManager = query["fieldManager"],
        fieldValidation = FieldValidation.entries.firstOrNull { it.value == query["fieldValidation"] },
    )

    private fun patchOf(request: HttpRequestData, query: Parameters, body: String): Patch =
        when (request.body.contentType?.let { "${it.contentType}/${it.contentSubtype}" }) {
            "application/json-patch+json" -> Patch.Json(body)
            "application/strategic-merge-patch+json" -> Patch.StrategicMerge(body)
            "application/apply-patch+yaml" -> Patch.Apply(body, query["fieldManager"] ?: "", force = query["force"] == "true")
            else -> Patch.Merge(body)
        }

    /**
     * The options of a DELETE as a 1.37 server reads them: from the body when there is one, and from the query only
     * when there is none. A body that names no dry run makes the delete real, whatever the query says.
     */
    private fun deleteOptions(body: String, query: Parameters): DeleteOptions {
        if (body.isBlank()) return DeleteOptions(dryRun = query["dryRun"] == "All")
        val json = KubeJson.parseObject(body).element
        val preconditions = json.obj("preconditions")
        return DeleteOptions(
            gracePeriodSeconds = json.long("gracePeriodSeconds"),
            propagationPolicy = PropagationPolicy.entries.firstOrNull { it.value == json.string("propagationPolicy") },
            preconditions = preconditions?.let { Preconditions(it.string("uid"), it.string("resourceVersion")) },
            dryRun = (json["dryRun"] as? JsonArray)?.isNotEmpty() == true,
        )
    }

    companion object {
        private const val OK = 200
        private const val CREATED = 201
        private const val METHOD_NOT_ALLOWED = 405

        fun statusJson(status: KubeStatus): JsonObject = buildJsonObject {
            put("kind", "Status")
            put("apiVersion", "v1")
            put("status", status.status ?: if (status.code in 200..299) "Success" else "Failure")
            status.reason?.let { put("reason", it) }
            status.message?.let { put("message", it) }
            put("code", status.code)
            status.details?.let { details ->
                put(
                    "details",
                    buildJsonObject {
                        details.name?.let { put("name", it) }
                        details.group?.let { put("group", it) }
                        details.kind?.let { put("kind", it) }
                        details.uid?.let { put("uid", it) }
                        if (details.causes.isNotEmpty()) {
                            put(
                                "causes",
                                buildJsonArray {
                                    for (cause in details.causes) {
                                        add(
                                            buildJsonObject {
                                                cause.reason?.let { put("reason", it) }
                                                cause.message?.let { put("message", it) }
                                                cause.field?.let { put("field", it) }
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    },
                )
            }
        }

        fun listJson(list: KubeList): String = buildJsonObject {
            put("kind", "List")
            put("apiVersion", "v1")
            put("metadata", metadata(list.resourceVersion, list.continueToken, list.remainingItemCount))
            put("items", JsonArray(list.items.map { it.raw }))
        }.toString()

        fun tableJson(table: KubeTable): String = if (!table.serverRendered) {
            listJson(KubeList(table.rows.mapNotNull { it.obj }, table.resourceVersion, table.continueToken, table.remainingItemCount))
        } else {
            buildJsonObject {
                put("kind", "Table")
                put("apiVersion", "meta.k8s.io/v1")
                put("metadata", metadata(table.resourceVersion, table.continueToken, table.remainingItemCount))
                put("columnDefinitions", columnsJson(table.columns))
                put("rows", JsonArray(table.rows.map(::rowJson)))
            }.toString()
        }

        fun watchEventJson(event: WatchEvent<KubeObject>): String = when (event) {
            is WatchEvent.Bookmark -> bookmarkJson(event)
            is WatchEvent.Added -> frame("ADDED", event.obj.raw)
            is WatchEvent.Modified -> frame("MODIFIED", event.obj.raw)
            is WatchEvent.Deleted -> frame("DELETED", event.obj.raw)
        }

        fun tableEventJson(event: TableWatchEvent): String {
            val inner = event.event
            if (inner is WatchEvent.Bookmark) return bookmarkJson(inner)
            val (type, row) = when (inner) {
                is WatchEvent.Added -> "ADDED" to inner.obj
                is WatchEvent.Modified -> "MODIFIED" to inner.obj
                is WatchEvent.Deleted -> "DELETED" to inner.obj
                is WatchEvent.Bookmark -> error("handled above")
            }
            if (!event.serverRendered) return frame(type, row.obj?.raw ?: JsonObject(emptyMap()))
            val tableObject = buildJsonObject {
                put("kind", "Table")
                put("apiVersion", "meta.k8s.io/v1")
                put("columnDefinitions", columnsJson(event.columns))
                put("rows", JsonArray(listOf(rowJson(row))))
            }
            return frame(type, tableObject)
        }

        private fun frame(type: String, obj: JsonElement): String = buildJsonObject {
            put("type", type)
            put("object", obj)
        }.toString()

        private fun bookmarkJson(bookmark: WatchEvent.Bookmark): String = frame(
            "BOOKMARK",
            buildJsonObject {
                put(
                    "metadata",
                    buildJsonObject {
                        put("resourceVersion", bookmark.resourceVersion)
                        if (bookmark.initialEventsEnd) {
                            put("annotations", buildJsonObject { put(WatchEvents.INITIAL_EVENTS_END_ANNOTATION, "true") })
                        }
                    },
                )
            },
        )

        private fun rowJson(row: TableRow): JsonObject = buildJsonObject {
            put("cells", JsonArray(row.cells))
            row.obj?.let { put("object", it.raw) }
        }

        private fun columnsJson(columns: List<TableColumn>): JsonArray = buildJsonArray {
            for (column in columns) {
                add(
                    buildJsonObject {
                        put("name", column.name)
                        put("type", column.type)
                        column.format?.let { put("format", it) }
                        column.description?.let { put("description", it) }
                        put("priority", column.priority)
                    },
                )
            }
        }

        private fun metadata(resourceVersion: String?, continueToken: String?, remaining: Long?): JsonObject = buildJsonObject {
            resourceVersion?.let { put("resourceVersion", it) }
            continueToken?.let { put("continue", it) }
            remaining?.let { put("remainingItemCount", JsonPrimitive(it)) }
        }
    }
}
