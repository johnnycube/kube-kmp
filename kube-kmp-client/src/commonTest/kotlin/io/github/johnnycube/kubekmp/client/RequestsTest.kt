package io.github.johnnycube.kubekmp.client

import io.github.johnnycube.kubekmp.core.GroupVersionResource
import io.github.johnnycube.kubekmp.core.InvalidPathException
import io.github.johnnycube.kubekmp.core.JsonLimits
import io.github.johnnycube.kubekmp.core.KubeException
import io.github.johnnycube.kubekmp.core.KubeLimits
import io.github.johnnycube.kubekmp.core.KubeMediaTypes
import io.github.johnnycube.kubekmp.core.KubeObject
import io.github.johnnycube.kubekmp.core.ResourceRef
import io.github.johnnycube.kubekmp.core.SizeLimit
import io.github.johnnycube.kubekmp.core.TransportFailure
import io.github.johnnycube.kubekmp.transport.HttpMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OptionsTest {
    @Test
    fun listDefaultsToAPageOf500() {
        assertEquals(listOf("limit" to "500"), ListOptions().toQuery())
        assertEquals(emptyList(), ListOptions(limit = null).toQuery())
        val options = ListOptions(
            labelSelector = "app=api",
            resourceVersion = "0",
            resourceVersionMatch = ResourceVersionMatch.NOT_OLDER_THAN,
        )
        assertEquals(
            listOf("labelSelector" to "app=api", "limit" to "500", "resourceVersion" to "0", "resourceVersionMatch" to "NotOlderThan"),
            options.toQuery(),
        )
        assertEquals(ListOptions(labelSelector = "app=api", continueToken = "c"), options.nextPage("c"))
        // The body limit is no query parameter, and the next page keeps it.
        val bounded = ListOptions(maxBodyBytes = 2_000)
        assertEquals(ListOptions().toQuery(), bounded.toQuery())
        assertEquals(2_000, bounded.nextPage("c").maxBodyBytes)
    }

    @Test
    fun listOptionsRejectInvalidCombinations() {
        assertFailsWith<IllegalArgumentException> { ListOptions(resourceVersionMatch = ResourceVersionMatch.EXACT) }
        assertFailsWith<IllegalArgumentException> { ListOptions(limit = 0) }
        assertFailsWith<IllegalArgumentException> { ListOptions(maxBodyBytes = 0) }
        assertFailsWith<IllegalArgumentException> { ListOptions(maxBodyBytes = KubeLimits.MAX_BODY_BYTES + 1) }
        assertFailsWith<IllegalArgumentException> {
            ListOptions(continueToken = "c", resourceVersion = "1", resourceVersionMatch = ResourceVersionMatch.EXACT)
        }
    }

    @Test
    fun watchOptionsAreSeparateAndValidated() {
        assertEquals(
            listOf("watch" to "true", "resourceVersion" to "42", "allowWatchBookmarks" to "true", "timeoutSeconds" to "300"),
            WatchOptions(resourceVersion = "42", timeoutSeconds = 300).toQuery(),
        )
        assertEquals(
            listOf(
                "watch" to "true",
                "resourceVersion" to "",
                "resourceVersionMatch" to "NotOlderThan",
                "sendInitialEvents" to "true",
                "allowWatchBookmarks" to "true",
            ),
            WatchOptions.initialEvents().toQuery(),
        )
        assertFailsWith<IllegalArgumentException> { WatchOptions(sendInitialEvents = true) }
        assertFailsWith<IllegalArgumentException> {
            WatchOptions(sendInitialEvents = true, resourceVersionMatch = ResourceVersionMatch.NOT_OLDER_THAN, allowWatchBookmarks = false)
        }
        assertFailsWith<IllegalArgumentException> { WatchOptions(resourceVersionMatch = ResourceVersionMatch.EXACT) }
    }

    @Test
    fun deleteOptionsBecomeABody() {
        val body = DeleteOptions(
            gracePeriodSeconds = 0,
            propagationPolicy = PropagationPolicy.FOREGROUND,
            preconditions = Preconditions(uid = "u-1", resourceVersion = "7"),
            dryRun = true,
        ).toBody().toString()
        assertEquals(
            """{"kind":"DeleteOptions","apiVersion":"v1","gracePeriodSeconds":0,"propagationPolicy":"Foreground",""" +
                """"preconditions":{"uid":"u-1","resourceVersion":"7"},"dryRun":["All"]}""",
            body,
        )
        assertFailsWith<IllegalArgumentException> { DeleteOptions(gracePeriodSeconds = -1) }
    }

    @Test
    fun writeOptionsCarryFieldManagerAndValidation() {
        assertEquals(
            listOf("dryRun" to "All", "fieldManager" to "pock8s", "fieldValidation" to "Strict"),
            WriteOptions(dryRun = true, fieldManager = "pock8s", fieldValidation = FieldValidation.STRICT).toQuery(),
        )
        assertFailsWith<IllegalArgumentException> { WriteOptions(fieldManager = " ") }
    }
}

class RequestsTest {
    private val pods = ResourceRef(GroupVersionResource("", "v1", "pods"), namespaced = true)
    private val deployments = ResourceRef(GroupVersionResource("apps", "v1", "deployments"), namespaced = true)
    private val pod = KubeObject.parse("""{"apiVersion":"v1","kind":"Pod","metadata":{"name":"a","namespace":"shop"}}""")

    @Test
    fun readsAndWatches() {
        val list = KubeRequests.list(pods.inNamespace("shop"), ListOptions())
        assertEquals(HttpMethod.GET, list.method)
        assertEquals("/api/v1/namespaces/shop/pods?limit=500", list.pathAndQuery)
        assertFalse(list.streaming)
        val table = KubeRequests.listTable(pods.allNamespaces(), ListOptions(limit = null), TableOptions(IncludeObject.OBJECT))
        assertEquals("/api/v1/pods?includeObject=Object", table.pathAndQuery)
        assertEquals(KubeMediaTypes.TABLE, table.accept)
        val watch = KubeRequests.watchTable(pods.allNamespaces(), WatchOptions(resourceVersion = "5"), TableOptions(IncludeObject.OBJECT))
        assertTrue(watch.streaming)
        assertEquals("/api/v1/pods?watch=true&resourceVersion=5&allowWatchBookmarks=true&includeObject=Object", watch.pathAndQuery)
        assertEquals("/api/v1/namespaces/shop/pods/a", KubeRequests.get(pods.obj("a", "shop"), GetOptions()).pathAndQuery)
        assertEquals("/version", KubeRequests.serverVersion().path)
    }

    @Test
    fun bodyLimitsReachTheRequest() {
        assertNull(KubeRequests.list(pods.inNamespace("shop"), ListOptions()).maxBodyBytes)
        val bounded = ListOptions(labelSelector = "app=x", maxBodyBytes = 2_000)
        assertEquals(2_000, KubeRequests.list(pods.inNamespace("shop"), bounded).maxBodyBytes)
        assertEquals(2_000, KubeRequests.listTable(pods.inNamespace("shop"), bounded, TableOptions()).maxBodyBytes)
        assertEquals(3_000, KubeRequests.raw(RawGet.of(listOf("openapi", "v3"), maxBodyBytes = 3_000)).maxBodyBytes)
        assertEquals(4_000, KubeRequests.raw(RawGet.of(pods.obj("a", "shop").subresource("log"), maxBodyBytes = 4_000)).maxBodyBytes)
        assertNull(KubeRequests.raw(RawGet.of(listOf("version"))).maxBodyBytes)
        // A delete of a collection reads its answer after the delete happened: never cut short by the list's limit.
        assertNull(KubeRequests.deleteCollection(pods.inNamespace("shop"), bounded, DeleteOptions()).maxBodyBytes)
        assertNull(bounded.withoutPaging().maxBodyBytes)
        for (bad in listOf(0L, -1L, KubeLimits.MAX_BODY_BYTES + 1)) {
            assertFailsWith<IllegalArgumentException> { RawGet.of(listOf("version"), maxBodyBytes = bad) }
            assertFailsWith<IllegalArgumentException> { RawGet.of(pods.obj("a", "shop"), maxBodyBytes = bad) }
        }
    }

    @Test
    fun writesUseTheDefaultFieldManagerUnlessSet() {
        val create = KubeRequests.create(pods.inNamespace("shop"), pod, CreateOptions(), defaultFieldManager = "pock8s")
        assertEquals(HttpMethod.POST, create.method)
        assertEquals("/api/v1/namespaces/shop/pods?fieldManager=pock8s", create.pathAndQuery)
        assertEquals(pod.raw.toString(), create.body)
        val update = KubeRequests.update(pods.obj("a", "shop"), pod, UpdateOptions(WriteOptions(fieldManager = "me")), "pock8s")
        assertEquals(HttpMethod.PUT, update.method)
        assertEquals("/api/v1/namespaces/shop/pods/a?fieldManager=me", update.pathAndQuery)
    }

    @Test
    fun createAndDeleteCollectionNeedOneNamespace() {
        assertFailsWith<InvalidPathException> { KubeRequests.create(pods.allNamespaces(), pod, CreateOptions()) }
        assertFailsWith<InvalidPathException> { KubeRequests.deleteCollection(pods.allNamespaces(), ListOptions(), DeleteOptions()) }
        val selected = ListOptions(labelSelector = "app=x", limit = null)
        val collection = KubeRequests.deleteCollection(pods.inNamespace("shop"), selected, DeleteOptions())
        assertEquals(HttpMethod.DELETE, collection.method)
        assertEquals("/api/v1/namespaces/shop/pods?labelSelector=app%3Dx", collection.pathAndQuery)
    }

    @Test
    fun deletingEverythingHasToBeSaid() {
        val shop = pods.inNamespace("shop")
        val refused = listOf(
            ListOptions(),
            ListOptions(labelSelector = ""),
            ListOptions(labelSelector = " "),
            ListOptions(fieldSelector = "\t"),
            ListOptions(fieldSelector = " , "),
            ListOptions(labelSelector = "app=x", fieldSelector = ""),
        )
        for (list in refused) {
            assertFailsWith<IllegalArgumentException>("$list") { KubeRequests.deleteCollection(shop, list, DeleteOptions()) }
        }
        for (list in refused.drop(1) + ListOptions(labelSelector = "app=x")) {
            assertFailsWith<IllegalArgumentException>("$list") {
                KubeRequests.deleteCollection(shop, list, DeleteOptions(), everything = true)
            }
        }
        val all = KubeRequests.deleteCollection(shop, ListOptions(), DeleteOptions(), everything = true)
        assertEquals("/api/v1/namespaces/shop/pods", all.pathAndQuery)
        val byField = KubeRequests.deleteCollection(shop, ListOptions(fieldSelector = "status.phase=Failed"), DeleteOptions())
        assertEquals("/api/v1/namespaces/shop/pods?fieldSelector=status.phase%3DFailed", byField.pathAndQuery)
    }

    @Test
    fun anObjectWriteNeverReachesIntoAPodOrANode() {
        for (name in listOf("exec", "attach", "portforward", "proxy")) {
            val target = pods.obj("a", "shop").subresource(name)
            assertFailsWith<IllegalArgumentException>(name) { KubeRequests.update(target, pod, UpdateOptions()) }
            assertFailsWith<IllegalArgumentException>(name) { KubeRequests.patch(target, Patch.Merge("{}"), PatchOptions()) }
            assertFailsWith<IllegalArgumentException>(name) { KubeRequests.delete(target, DeleteOptions()) }
        }
        assertEquals("/api/v1/namespaces/shop/pods/proxy", KubeRequests.delete(pods.obj("proxy", "shop"), DeleteOptions()).path)
    }

    @Test
    fun aDeleteAnswerWithoutAnObjectIsStillADelete() {
        for ((code, body) in listOf(204 to "", 200 to " \n", 202 to "OK", 200 to """["a"]""")) {
            val deleted = assertIs<DeleteResult.Deleted>(KubeResponses.delete(code, body, JsonLimits()))
            assertEquals(code, deleted.status.code)
            assertTrue(deleted.status.isSuccess)
            assertNull(deleted.status.details)
        }
    }

    @Test
    fun aDeleteAnswerPastTheLimitsIsNoObjectThatIsGone() {
        // The object has a finalizer, so it is still there: Deleted would say the opposite.
        val terminating = """{"kind":"ConfigMap","metadata":{"name":"a","deletionTimestamp":"2026-01-01T00:00:00Z",""" +
            """"finalizers":["example.com/hold"]},"data":{"a":"1","b":"2","c":"3"}}"""
        assertIs<DeleteResult.Object>(KubeResponses.delete(200, terminating, JsonLimits()))
        for (limits in listOf(JsonLimits(maxElements = 5), JsonLimits(maxDepth = 1))) {
            val error = assertFailsWith<KubeException.Decode> { KubeResponses.delete(200, terminating, limits) }
            assertTrue(error.overLimit)
        }
    }

    @Test
    fun patchesCarryTheirContentType() {
        val scale = deployments.obj("api", "shop").subresource("scale")
        val merge = KubeRequests.patch(scale, Patch.Merge("""{"spec":{"replicas":3}}"""), PatchOptions(), defaultFieldManager = "pock8s")
        assertEquals("application/merge-patch+json", merge.contentType)
        assertEquals("/apis/apps/v1/namespaces/shop/deployments/api/scale?fieldManager=pock8s", merge.pathAndQuery)
        val apply = KubeRequests.patch(deployments.obj("api", "shop"), Patch.Apply("{}", "pock8s", force = true), PatchOptions(), "other")
        assertEquals("application/apply-patch+yaml", apply.contentType)
        assertEquals("/apis/apps/v1/namespaces/shop/deployments/api?fieldManager=pock8s&force=true", apply.pathAndQuery)
        assertFailsWith<IllegalArgumentException> {
            KubeRequests.patch(deployments.obj("api", "shop"), Patch.Apply("{}", "a"), PatchOptions(WriteOptions(fieldManager = "b")))
        }
        assertFailsWith<IllegalArgumentException> { Patch.Apply("{}", "") }
    }

    @Test
    fun rawRequestsAreBuiltFromValidatedSegments() {
        val openapi = KubeRequests.raw(RawGet.of(listOf("openapi", "v3", "apis", "apps", "v1"), listOf("hash" to "abc")))
        assertEquals("/openapi/v3/apis/apps/v1?hash=abc", openapi.pathAndQuery)
        val log = KubeRequests.raw(RawGet.of(pods.obj("a", "shop").subresource("log"), listOf("tailLines" to "100"), accept = "text/plain"))
        assertEquals("/api/v1/namespaces/shop/pods/a/log?tailLines=100", log.pathAndQuery)
        assertEquals("text/plain", log.accept)
        assertFailsWith<InvalidPathException> { RawGet.of(listOf("api", "..", "x")) }
        assertFailsWith<InvalidPathException> { RawGet.of(listOf("version"), accept = "a\r\nX: y") }
        // Never into a pod or node: these are not reads.
        for (segment in listOf("exec", "attach", "portforward", "proxy")) {
            assertFailsWith<IllegalArgumentException> { RawGet.of(listOf("api", "v1", "namespaces", "shop", "pods", "a", segment)) }
            assertFailsWith<IllegalArgumentException> { RawGet.of(listOf("api", "v1", "nodes", "n1", segment, "metrics")) }
            assertFailsWith<IllegalArgumentException> { RawGet.of(pods.obj("a", "shop").subresource(segment)) }
            // get of such a subresource is refused too: GET .../services/web/proxy/shutdown would reach the workload.
            assertFailsWith<IllegalArgumentException> { KubeRequests.get(pods.obj("a", "shop").subresource(segment), GetOptions()) }
        }
        // An object of such a name is still read.
        assertEquals("/api/v1/namespaces/shop/pods/proxy", KubeRequests.get(pods.obj("proxy", "shop"), GetOptions()).pathAndQuery)
    }
}

class ResponsesTest {
    private val limits = JsonLimits()

    @Test
    fun decodesListsWithPagingFields() {
        val list = KubeResponses.list(
            """{"kind":"PodList","metadata":{"resourceVersion":"9","continue":"next","remainingItemCount":12},
               "items":[{"metadata":{"name":"a"}},"junk",{"metadata":{"name":"b"}}]}""",
            limits,
        )
        assertEquals(listOf("a", "b"), list.items.map { it.name })
        assertEquals("9", list.resourceVersion)
        assertEquals("next", list.continueToken)
        assertEquals(12L, list.remainingItemCount)
        assertFailsWith<KubeException.Decode> { KubeResponses.list("""{"kind":"Pod"}""", limits) }
    }

    @Test
    fun tableRequestsFallBackToSynthesizedTables() {
        val table = KubeResponses.table("""{"kind":"NodeMetricsList","items":[{"metadata":{"name":"n1"}}]}""", limits)
        assertFalse(table.serverRendered)
        assertEquals("n1", table.rows.single().obj?.name)
    }

    @Test
    fun deleteResultsDistinguishGoneFromPending() {
        val gone = KubeResponses.delete(200, """{"kind":"Status","apiVersion":"v1","status":"Success","details":{"name":"a"}}""", limits)
        val deleted = assertIs<DeleteResult.Deleted>(gone)
        assertEquals(200, deleted.status.code)
        assertEquals("a", deleted.status.details?.name)
        val pending = KubeResponses.delete(
            202,
            """{"kind":"Pod","metadata":{"name":"a","deletionTimestamp":"2026-12-05T10:00:00Z","finalizers":["x"]}}""",
            limits,
        )
        assertTrue(assertIs<DeleteResult.Object>(pending).stillExists)
    }

    @Test
    fun aDeleteAnsweredWithTheObjectSaysWhetherTheObjectIsStillThere() {
        // The answers of a 1.37 server, shortened to what counts.
        fun answer(kind: String, metadata: String, rest: String = "") =
            assertIs<DeleteResult.Object>(
                KubeResponses.delete(200, """{"apiVersion":"v1","kind":"$kind","metadata":{"name":"a"$metadata}$rest}""", limits),
            )
        // Gone: a Service comes back as it was. A Pod deleted with grace period 0, or one that never had a node,
        // carries a timestamp and a grace period of 0, and nothing to wait for.
        assertFalse(answer("Service", "").stillExists)
        assertFalse(answer("ServiceAccount", "").stillExists)
        assertFalse(answer("Pod", ""","deletionTimestamp":"2026-12-07T09:38:43Z","deletionGracePeriodSeconds":0""").stillExists)
        // Still there: a grace period to wait for, or finalizers (pvc-protection, foregroundDeletion, a Job's orphan).
        assertTrue(answer("Pod", ""","deletionTimestamp":"2026-12-07T09:39:13Z","deletionGracePeriodSeconds":30""").stillExists)
        val deleted = ""","deletionTimestamp":"2026-12-07T09:38:43Z","deletionGracePeriodSeconds":0"""
        val protected = """$deleted,"finalizers":["kubernetes.io/pvc-protection"]"""
        assertTrue(answer("PersistentVolumeClaim", protected).stillExists)
        assertTrue(answer("Job", ""","deletionTimestamp":"2026-12-07T09:38:46Z","finalizers":["orphan"]""").stillExists)
        // A Namespace: a timestamp, no grace period, no finalizers in its metadata. What holds it is in its spec,
        // and it stays until its contents are gone.
        val namespace = answer(
            "Namespace",
            ""","deletionTimestamp":"2026-12-07T10:23:04Z"""",
            ""","spec":{"finalizers":["kubernetes"]},"status":{"phase":"Terminating"}""",
        )
        assertTrue(namespace.stillExists)
        // When the answer does not say, the object counts as still there: a timestamp without a grace period, and
        // finalizers in the spec whatever else the answer holds.
        assertTrue(
            answer(
                "Namespace",
                ""","deletionTimestamp":"2026-12-07T10:23:04Z"""",
                ""","spec":{},"status":{"phase":"Terminating"}""",
            ).stillExists,
        )
        assertTrue(answer("Widget", ""","deletionTimestamp":"2026-12-07T10:23:04Z"""").stillExists)
        val held = ""","deletionTimestamp":"2026-12-07T10:23:04Z","deletionGracePeriodSeconds":0"""
        assertTrue(answer("Namespace", held, ""","spec":{"finalizers":["kubernetes"]}""").stillExists)
        // Finalizers without a deletion timestamp are an object nobody deleted: the answer of a server that deleted
        // at once and sent the object as it was.
        assertFalse(answer("ConfigMap", ""","finalizers":["x/y"]""").stillExists)
        // The object's own flag says less: a deletion was asked for.
        assertTrue(answer("Pod", ""","deletionTimestamp":"2026-12-07T09:38:43Z","deletionGracePeriodSeconds":0""").obj.isTerminating)
    }

    @Test
    fun aDeleteCollectionAnswerIsTheListOrSaysThatThereIsNone() {
        val listed =
            assertIs<DeleteCollectionResult.Objects>(KubeResponses.deletedCollection(200, podList("12", "ignored", "a", "b"), limits))
        assertEquals(listOf("a", "b"), listed.items.map { it.name })
        assertEquals("12", listed.resourceVersion)
        // Nothing matched: the server still answers with a list, an empty one.
        val nothing = """{"kind":"ConfigMapList","apiVersion":"v1","metadata":{"resourceVersion":"41202"},"items":[]}"""
        assertEquals(DeleteCollectionResult.Objects(emptyList(), "41202"), KubeResponses.deletedCollection(200, nothing, limits))
        // No list: what was deleted is not known, and that is not the same as nothing.
        val status = assertIs<DeleteCollectionResult.Unlisted>(
            KubeResponses.deletedCollection(200, """{"kind":"Status","apiVersion":"v1","status":"Success"}""", limits),
        )
        assertEquals("Success", status.status?.status)
        assertEquals(200, status.status?.code)
        assertEquals(DeleteCollectionResult.Unlisted(), KubeResponses.deletedCollection(200, "", limits))
        assertEquals(DeleteCollectionResult.Unlisted(), KubeResponses.deletedCollection(200, """{"kind":"Something"}""", limits))
        // Not even JSON: the delete has likely happened all the same, so this is no failure either.
        assertEquals(DeleteCollectionResult.Unlisted(), KubeResponses.deletedCollection(200, "not json", limits))
        assertEquals(DeleteCollectionResult.Unlisted(), KubeResponses.deletedCollection(200, """["a"]""", limits))
    }

    @Test
    fun decodesServerVersion() {
        val version = KubeResponses.serverVersion("""{"major":"1","minor":"31+","gitVersion":"v1.31.2-eks-1","platform":"linux/arm64"}""")
        assertEquals(31, version.minorNumber)
        assertEquals("v1.31.2-eks-1", version.gitVersion)
        assertNull(ServerVersion("1", "x", "").minorNumber)
        assertFailsWith<KubeException.Decode> { KubeResponses.serverVersion("""{"gitVersion":"v1"}""") }
    }
}

class WatchLineFramerTest {
    @Test
    fun splitsChunksIntoLines() {
        val framer = WatchLineFramer(maxLineBytes = 64)
        assertEquals(emptyList(), framer.push("""{"a":""".encodeToByteArray()))
        assertEquals(listOf("""{"a":1}""", """{"b":2}"""), framer.push("1}\r\n{\"b\":2}\n\n{\"c\"".encodeToByteArray()))
        assertEquals(
            """{"c":3}""",
            run {
                framer.push(":3}".encodeToByteArray())
                framer.finish()
            },
        )
        assertNull(framer.finish())
    }

    @Test
    fun keepsMultiByteCharactersSplitAcrossChunks() {
        val framer = WatchLineFramer(maxLineBytes = 64)
        val bytes = "\"ü\"\n".encodeToByteArray()
        assertEquals(emptyList(), framer.push(bytes, 0, 2))
        assertEquals(listOf("\"ü\""), framer.push(bytes, 2, bytes.size - 2))
    }

    @Test
    fun failsOnOverlongLinesBeforeBufferingThem() {
        val framer = WatchLineFramer(maxLineBytes = 8)
        val error = assertFailsWith<KubeException.Transport> { framer.push(ByteArray(100) { 'x'.code.toByte() }) }
        assertEquals(TransportFailure.ResponseTooLarge(SizeLimit.WATCH_LINE, 8), error.failure)
    }
}
