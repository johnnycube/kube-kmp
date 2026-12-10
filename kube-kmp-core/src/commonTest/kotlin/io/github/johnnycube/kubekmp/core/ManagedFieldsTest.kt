package io.github.johnnycube.kubekmp.core

import io.github.johnnycube.kubekmp.core.FieldSet.Element
import io.github.johnnycube.kubekmp.core.Owner.Coverage
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A Deployment in the shape a Kubernetes 1.3x server writes after `kubectl create deployment`, `kubectl scale` (through
 * the `scale` subresource), `kubectl edit` of the image and the args, and the deployment controller's status. Written
 * after the shapes the server's source and the live tests show; the live run of the reader against objects kubectl made
 * is a live test.
 */
private val DEPLOYMENT = """
{"apiVersion":"apps/v1","kind":"Deployment",
 "metadata":{"name":"web","namespace":"shop","uid":"u-1","resourceVersion":"812","generation":3,
  "labels":{"app":"web"},"annotations":{"deployment.kubernetes.io/revision":"2"},
  "managedFields":[
   {"manager":"kubectl-create","operation":"Update","apiVersion":"apps/v1","time":"2026-12-01T10:00:00Z","fieldsType":"FieldsV1",
    "fieldsV1":{"f:metadata":{"f:labels":{".":{},"f:app":{}}},
     "f:spec":{"f:progressDeadlineSeconds":{},"f:revisionHistoryLimit":{},"f:selector":{},
      "f:strategy":{"f:rollingUpdate":{".":{},"f:maxSurge":{},"f:maxUnavailable":{}},"f:type":{}},
      "f:template":{"f:metadata":{"f:labels":{".":{},"f:app":{}}},
       "f:spec":{"f:containers":{"k:{\"name\":\"web\"}":{".":{},"f:imagePullPolicy":{},"f:name":{},
         "f:ports":{".":{},"k:{\"containerPort\":80,\"protocol\":\"TCP\"}":{".":{},"f:containerPort":{},"f:protocol":{}}},
         "f:resources":{},"f:terminationMessagePath":{},"f:terminationMessagePolicy":{}}},
        "f:dnsPolicy":{},"f:restartPolicy":{},"f:schedulerName":{},"f:securityContext":{},"f:terminationGracePeriodSeconds":{}}}}}},
   {"manager":"kubectl","operation":"Update","apiVersion":"autoscaling/v1","time":"2026-12-01T10:05:00Z","fieldsType":"FieldsV1",
    "fieldsV1":{"f:spec":{"f:replicas":{}}},"subresource":"scale"},
   {"manager":"kubectl-edit","operation":"Update","apiVersion":"apps/v1","time":"2026-12-01T10:10:00Z","fieldsType":"FieldsV1",
    "fieldsV1":{"f:spec":{"f:template":{"f:spec":{"f:containers":{"k:{\"name\":\"web\"}":{"f:args":{},"f:image":{}}}}}}}},
   {"manager":"kube-controller-manager","operation":"Update","apiVersion":"apps/v1","time":"2026-12-01T10:10:01Z","fieldsType":"FieldsV1",
    "fieldsV1":{"f:metadata":{"f:annotations":{".":{},"f:deployment.kubernetes.io/revision":{}}},
     "f:status":{"f:availableReplicas":{},
      "f:conditions":{".":{},"k:{\"type\":\"Available\"}":{".":{},"f:lastTransitionTime":{},"f:status":{},"f:type":{}}},
      "f:replicas":{}}},"subresource":"status"}]},
 "spec":{"replicas":3,"selector":{"matchLabels":{"app":"web"}},
  "template":{"metadata":{"labels":{"app":"web"}},
   "spec":{"containers":[
    {"name":"sidecar","image":"busybox"},
    {"name":"web","image":"nginx:1.27","args":["--a","--b"],"imagePullPolicy":"IfNotPresent",
     "ports":[{"containerPort":80,"protocol":"TCP"}]}]}}},
 "status":{"replicas":3,"availableReplicas":3,"conditions":[{"type":"Progressing","status":"True"},{"type":"Available","status":"True"}]}}
"""

/**
 * A ConfigMap two managers applied (alice owns `a` and `c`, pock8s co-owns `a`), one patched (bob owns `b`), with a
 * finalizer set item and the annotation of a client-side `kubectl apply`.
 */
private val CONFIG_MAP = """
{"apiVersion":"v1","kind":"ConfigMap",
 "metadata":{"name":"settings","namespace":"shop","finalizers":["example.com/keep"],
  "annotations":{"kubectl.kubernetes.io/last-applied-configuration":"{}"},
  "managedFields":[
   {"manager":"alice","operation":"Apply","apiVersion":"v1","time":"2026-12-02T08:00:00Z","fieldsType":"FieldsV1",
    "fieldsV1":{"f:data":{"f:a":{},"f:c":{}},"f:metadata":{"f:finalizers":{"v:\"example.com/keep\"":{}}}}},
   {"manager":"pock8s","operation":"Apply","apiVersion":"v1","time":"2026-12-02T08:01:00Z","fieldsType":"FieldsV1",
    "fieldsV1":{"f:data":{"f:a":{}}}},
   {"manager":"bob","operation":"Update","apiVersion":"v1","time":"2026-12-02T08:02:00Z","fieldsType":"FieldsV1",
    "fieldsV1":{"f:data":{"f:b":{}}}},
   {"manager":"kubectl-client-side-apply","operation":"Update","apiVersion":"v1","time":"2026-12-02T07:00:00Z","fieldsType":"FieldsV1",
    "fieldsV1":{"f:metadata":{"f:annotations":{".":{},"f:kubectl.kubernetes.io/last-applied-configuration":{}}}}}]},
 "data":{"a":"1","b":"2","c":"3"}}
"""

/**
 * The shapes the review found on k3s v1.37.3: `kubectl create deployment` records `resources`, `securityContext` and
 * `selector` as members with nothing below them (`{}`), and `kubectl set resources --limits=cpu=500m` then owns
 * `resources.limits.cpu`. `resources` is a granular struct and the selector atomic, written the same way.
 */
private val SET_RESOURCES = """
{"apiVersion":"apps/v1","kind":"Deployment",
 "metadata":{"name":"web","namespace":"shop",
  "managedFields":[
   {"manager":"kubectl-create","operation":"Update","apiVersion":"apps/v1","time":"2026-12-10T09:00:00Z","fieldsType":"FieldsV1",
    "fieldsV1":{"f:metadata":{"f:labels":{".":{},"f:app":{}}},
     "f:spec":{"f:progressDeadlineSeconds":{},"f:replicas":{},"f:revisionHistoryLimit":{},"f:selector":{},
      "f:strategy":{"f:rollingUpdate":{".":{},"f:maxSurge":{},"f:maxUnavailable":{}},"f:type":{}},
      "f:template":{"f:metadata":{"f:labels":{".":{},"f:app":{}}},
       "f:spec":{"f:containers":{"k:{\"name\":\"web\"}":{".":{},"f:image":{},"f:imagePullPolicy":{},"f:name":{},
         "f:resources":{},"f:terminationMessagePath":{},"f:terminationMessagePolicy":{}}},
        "f:dnsPolicy":{},"f:restartPolicy":{},"f:schedulerName":{},"f:securityContext":{},"f:terminationGracePeriodSeconds":{}}}}}},
   {"manager":"kubectl-set","operation":"Update","apiVersion":"apps/v1","time":"2026-12-10T09:01:00Z","fieldsType":"FieldsV1",
    "fieldsV1":{"f:spec":{"f:template":{"f:spec":{"f:containers":
     {"k:{\"name\":\"web\"}":{"f:resources":{"f:limits":{".":{},"f:cpu":{}}}}}}}}}}]},
 "spec":{"replicas":1,"selector":{"matchLabels":{"app":"web"}},
  "template":{"metadata":{"labels":{"app":"web"}},
   "spec":{"securityContext":{"runAsNonRoot":true},
    "containers":[{"name":"web","image":"nginx","resources":{"limits":{"cpu":"500m","memory":"1Gi"},"requests":{"cpu":"100m"}}}]}}}}
"""

/** `kubectl create configmap settings` (empty data, `f:data:{}`), then pock8s adds `a` with an update. */
private val EMPTY_THEN_FILLED = """
{"apiVersion":"v1","kind":"ConfigMap","metadata":{"name":"settings","namespace":"shop","managedFields":[
 {"manager":"kubectl-create","operation":"Update","apiVersion":"v1","time":"2026-12-10T09:00:00Z",
  "fieldsType":"FieldsV1","fieldsV1":{"f:data":{}}},
 {"manager":"pock8s","operation":"Update","apiVersion":"v1","time":"2026-12-10T09:02:00Z",
  "fieldsType":"FieldsV1","fieldsV1":{"f:data":{"f:a":{}}}}]},
 "data":{"a":"1","b":"2"}}
"""

class ManagedFieldsTest {
    private val deployment = KubeObject.parse(DEPLOYMENT)
    private val configMap = KubeObject.parse(CONFIG_MAP)

    private fun path(vararg steps: Any): List<PathStep> = steps.map {
        when (it) {
            is String -> PathStep.Field(it)
            is Int -> PathStep.Index(it)
            else -> error("a step is a name or an index")
        }
    }

    private fun owners(obj: KubeObject, vararg steps: Any): Map<String, Coverage> =
        ManagedFields.owners(obj, path(*steps)).associate { (it.entry.manager ?: "?") to it.coverage }

    @Test
    fun readsEveryEntryWithItsMetadata() {
        val entries = ManagedFields.of(deployment)
        assertEquals(listOf("kubectl-create", "kubectl", "kubectl-edit", "kube-controller-manager"), entries.map { it.manager })
        val scale = entries[1]
        assertEquals("Update", scale.operation)
        assertFalse(scale.isApply)
        assertEquals("autoscaling/v1", scale.apiVersion)
        assertEquals("2026-12-01T10:05:00Z", scale.time)
        assertEquals("scale", scale.subresource)
        assertEquals(ManagedFields.FIELDS_V1, scale.fieldsType)
        assertFalse(scale.fieldsUnreadable)
        assertEquals(listOf(listOf(Element.Field("spec"), Element.Field("replicas"))), scale.fields!!.members())
        assertNull(entries[0].subresource)
        assertTrue(ManagedFields.of(configMap).first().isApply)
        assertEquals(emptyList<ManagedFieldsEntry>(), ManagedFields.of(KubeObject.parse("""{"kind":"ConfigMap"}""")))
    }

    @Test
    fun whoOwnsWhatInTheDeployment() {
        assertEquals(mapOf("kubectl" to Coverage.FIELD), owners(deployment, "spec", "replicas"))
        // A keyed item is found by its index: web is the second container, the sets name it by its key.
        assertEquals(mapOf("kubectl-edit" to Coverage.FIELD), owners(deployment, "spec", "template", "spec", "containers", 1, "image"))
        // The item itself: kubectl-create made it (`.`), kubectl-edit owns fields in it.
        assertEquals(
            mapOf("kubectl-create" to Coverage.FIELD, "kubectl-edit" to Coverage.PART),
            owners(deployment, "spec", "template", "spec", "containers", 1),
        )
        // args is atomic: an item of it belongs to the owner of the list.
        assertEquals(
            mapOf("kubectl-edit" to Coverage.ENCLOSING),
            owners(deployment, "spec", "template", "spec", "containers", 1, "args", 0),
        )
        assertEquals(
            mapOf("kubectl-create" to Coverage.FIELD),
            owners(deployment, "spec", "template", "spec", "containers", 1, "ports", 0, "containerPort"),
        )
        // The sidecar is in no set, nor is a field nobody wrote.
        assertEquals(emptyMap<String, Coverage>(), owners(deployment, "spec", "template", "spec", "containers", 0, "image"))
        assertEquals(emptyMap<String, Coverage>(), owners(deployment, "spec", "paused"))
        // Status through the status subresource; a keyed condition by its index.
        assertEquals(mapOf("kube-controller-manager" to Coverage.FIELD), owners(deployment, "status", "conditions", 1, "status"))
        assertEquals(emptyMap<String, Coverage>(), owners(deployment, "status", "conditions", 0, "status"))
        // Labels: kubectl-create owns the map and its key; the map is part of spec.template.metadata.
        assertEquals(mapOf("kubectl-create" to Coverage.FIELD), owners(deployment, "metadata", "labels"))
        assertEquals(
            mapOf("kubectl-create" to Coverage.PART, "kubectl" to Coverage.PART, "kubectl-edit" to Coverage.PART),
            owners(deployment, "spec"),
        )
        // A LabelSelector is atomic in the schema, so the server records the selector as one member: what it holds is
        // enclosed.
        assertEquals(mapOf("kubectl-create" to Coverage.ENCLOSING), owners(deployment, "spec", "selector", "matchLabels", "app"))
        // An index past the end, or into something that is no list, finds nothing.
        assertEquals(emptyMap<String, Coverage>(), owners(deployment, "spec", "template", "spec", "containers", 7, "image"))
        assertEquals(emptyMap<String, Coverage>(), owners(deployment, "spec", "template", "spec", 0))
    }

    @Test
    fun sharedAppliedAndSetFieldsInTheConfigMap() {
        assertEquals(mapOf("alice" to Coverage.FIELD, "pock8s" to Coverage.FIELD), owners(configMap, "data", "a"))
        assertEquals(mapOf("bob" to Coverage.FIELD), owners(configMap, "data", "b"))
        assertEquals(mapOf("alice" to Coverage.FIELD), owners(configMap, "metadata", "finalizers", 0))
        assertEquals(
            mapOf("kubectl-client-side-apply" to Coverage.FIELD),
            owners(configMap, "metadata", "annotations", "kubectl.kubernetes.io/last-applied-configuration"),
        )
        // The same entries against an edited object: the finalizer moved to index 1, the reader follows the value.
        val edited = KubeObject.parse(CONFIG_MAP.replace("""["example.com/keep"]""", """["example.com/new","example.com/keep"]"""))
        val entries = ManagedFields.of(configMap)
        assertEquals(
            listOf("alice"),
            ManagedFields.owners(entries, path("metadata", "finalizers", 1), edited).map { it.entry.manager },
        )
        assertEquals(emptyList<Owner>(), ManagedFields.owners(entries, path("metadata", "finalizers", 0), edited))
    }

    @Test
    fun anEmptyMemberThatOthersOwnPartsOfIsNoAtomicValue() {
        val deployment = KubeObject.parse(SET_RESOURCES)
        val web = arrayOf<Any>("spec", "template", "spec", "containers", 0)
        assertEquals(mapOf("kubectl-set" to Coverage.FIELD), owners(deployment, *web, "resources", "limits", "cpu"))
        // memory sits in the struct that kubectl-set owns parts of: nobody owns it, kubectl-create does not enclose it.
        assertEquals(emptyMap<String, Coverage>(), owners(deployment, *web, "resources", "limits", "memory"))
        assertEquals(emptyMap<String, Coverage>(), owners(deployment, *web, "resources", "requests", "cpu"))
        assertEquals(
            mapOf("kubectl-create" to Coverage.FIELD, "kubectl-set" to Coverage.PART),
            owners(deployment, *web, "resources"),
        )
        // Nobody else owns anything below these, so the reader cannot tell atomic from empty: ENCLOSING, as documented.
        assertEquals(mapOf("kubectl-create" to Coverage.ENCLOSING), owners(deployment, "spec", "selector", "matchLabels", "app"))
        assertEquals(
            mapOf("kubectl-create" to Coverage.ENCLOSING),
            owners(deployment, "spec", "template", "spec", "securityContext", "runAsNonRoot"),
        )
        // FieldSet.coverage is one set alone and keeps saying what that set holds.
        val create = ManagedFields.of(deployment).first().fields!!
        assertEquals(Coverage.ENCLOSING, create.coverage(path(*web, "resources", "limits", "cpu"), deployment))

        val configMap = KubeObject.parse(EMPTY_THEN_FILLED)
        assertEquals(mapOf("pock8s" to Coverage.FIELD), owners(configMap, "data", "a"))
        assertEquals(emptyMap<String, Coverage>(), owners(configMap, "data", "b"))
        assertEquals(mapOf("kubectl-create" to Coverage.FIELD, "pock8s" to Coverage.PART), owners(configMap, "data"))
        // Two entries that both hold the same value whole still enclose it.
        val shared = KubeObject.parse(
            EMPTY_THEN_FILLED.replace("\"fieldsV1\":{\"f:data\":{\"f:a\":{}}}", "\"fieldsV1\":{\"f:data\":{}}"),
        )
        assertEquals(mapOf("kubectl-create" to Coverage.ENCLOSING, "pock8s" to Coverage.ENCLOSING), owners(shared, "data", "a"))
    }

    @Test
    fun aCutObjectNeverReadsAsNobodyOwnsThis() {
        // Small element limits cut the entries themselves, or the array, or the metadata: all of it says unreadable.
        for (max in listOf(3, 6, 12, 20, 40, 80, 120, 200)) {
            val cut = KubeObject.parse(CONFIG_MAP, JsonLimits(maxElements = max))
            if (!cut.truncated) continue
            val entries = ManagedFields.of(cut)
            assertTrue(entries.isNotEmpty(), "maxElements=$max")
            assertTrue(entries.all { it.fieldsUnreadable && it.fields == null }, "maxElements=$max")
            assertEquals(emptyList<Owner>(), ManagedFields.owners(cut, path("data", "a")), "maxElements=$max")
        }
        // Depth cuts too: the sets are deeper than 4 levels.
        val shallow = KubeObject.parse(CONFIG_MAP, JsonLimits(maxDepth = 4))
        assertTrue(shallow.truncated)
        assertTrue(ManagedFields.of(shallow).all { it.fieldsUnreadable })
        // A cut after the entries (in `data`) keeps the managers to name, and still reads no set: the cut may have
        // taken the items a key names.
        val late = (1..400).map { KubeObject.parse(CONFIG_MAP, JsonLimits(maxElements = it)) }.last { it.truncated }
        assertEquals(listOf("alice", "pock8s", "bob", "kubectl-client-side-apply"), ManagedFields.of(late).map { it.manager })
        assertTrue(ManagedFields.of(late).all { it.fieldsUnreadable })
        // A managedFields that is no array, or a placeholder in place of an entry, of the metadata or of a value.
        val notArray = KubeObject.parse("""{"metadata":{"managedFields":{"kubekmp.io/truncated":"elements"}}}""")
        assertEquals(listOf(true), ManagedFields.of(notArray).map { it.fieldsUnreadable })
        val placeholderEntry = KubeObject.parse("""{"metadata":{"managedFields":[{"kubekmp.io/truncated":"elements"}]}}""")
        assertEquals(listOf(true), ManagedFields.of(placeholderEntry).map { it.fieldsUnreadable })
        val placeholderType = KubeObject.parse(
            """{"metadata":{"managedFields":[{"manager":"m","fieldsType":{"kubekmp.io/truncated":"elements"}}]}}""",
        )
        assertEquals(listOf(true), ManagedFields.of(placeholderType).map { it.fieldsUnreadable })
        val placeholderMetadata = KubeObject.parse("""{"metadata":{"kubekmp.io/truncated":"depth"}}""")
        assertEquals(listOf(true), ManagedFields.of(placeholderMetadata).map { it.fieldsUnreadable })
        // An object that was not cut and has no managedFields has no entries.
        assertEquals(emptyList<ManagedFieldsEntry>(), ManagedFields.of(KubeObject.parse("""{"metadata":{"name":"x"}}""")))
    }

    @Test
    fun listKeysComeFromTheSets() {
        val entries = ManagedFields.of(deployment)
        assertEquals(listOf("name"), ManagedFields.listKeys(entries, path("spec", "template", "spec", "containers"), deployment))
        assertEquals(
            listOf("containerPort", "protocol"),
            ManagedFields.listKeys(entries, path("spec", "template", "spec", "containers", 1, "ports"), deployment),
        )
        assertEquals(listOf("type"), ManagedFields.listKeys(entries, path("status", "conditions"), deployment))
        // Unknown, so atomic: args, a list nobody names by key, a path that is not there.
        assertNull(ManagedFields.listKeys(entries, path("spec", "template", "spec", "containers", 1, "args"), deployment))
        assertNull(ManagedFields.listKeys(ManagedFields.of(configMap), path("metadata", "finalizers"), configMap))
        assertNull(ManagedFields.listKeys(entries, path("spec", "volumes"), deployment))
    }

    @Test
    fun membersAndTheirNotation() {
        val edit = ManagedFields.of(deployment)[2].fields!!
        assertEquals(
            listOf(
                ".spec.template.spec.containers[name=\"web\"].args",
                ".spec.template.spec.containers[name=\"web\"].image",
            ),
            edit.members().map { FieldSet.format(it) },
        )
        val ports = ManagedFields.of(deployment)[0].fields!!.members().map { FieldSet.format(it) }
        assertTrue(".spec.template.spec.containers[name=\"web\"]" in ports)
        assertTrue(".spec.template.spec.containers[name=\"web\"].ports[containerPort=80,protocol=\"TCP\"].protocol" in ports)
        assertEquals(
            "[=\"example.com/keep\"][3]",
            FieldSet.format(listOf(Element.Value(JsonPrimitive("example.com/keep")), Element.Index(3))),
        )
        assertEquals(
            ".metadata.finalizers[=\"example.com/keep\"]",
            ManagedFields.of(configMap)[0].fields!!.members().map {
                FieldSet.format(it)
            }[2],
        )
    }

    @Test
    fun toStringsHoldNoClusterValues() {
        val entry = ManagedFields.of(configMap)[0]
        assertEquals("ManagedFieldsEntry(alice, Apply, 7 nodes)", entry.toString())
        assertEquals("FieldSet(7 nodes)", entry.fields.toString())
        val hostile = KubeObject.parse(
            """{"metadata":{"managedFields":[""" +
                """{"manager":"evil\u0007\u202e","operation":"Update","fieldsType":"FieldsV1","fieldsV1":{}}]}}""",
        )
        assertEquals("ManagedFieldsEntry(evil\\u0007\\u202e, Update, 1 nodes)", ManagedFields.of(hostile).single().toString())
    }

    private fun entryOf(fieldsV1: String, fieldsType: String? = "FieldsV1"): ManagedFieldsEntry {
        val type = fieldsType?.let { ""","fieldsType":"$it"""" } ?: ""
        return ManagedFields.of(KubeObject.parse("""{"metadata":{"managedFields":[{"manager":"m"$type,"fieldsV1":$fieldsV1}]}}""")).single()
    }

    @Test
    fun anUnreadableSetIsNullAndFlaggedNeverPartlyRead() {
        val malformed = listOf(
            """{"x:a":{}}""",
            """{"f:a":{},"g":{}}""",
            """{"f:a":1}""",
            """{"f:a":{".":{"f:b":{}}}}""",
            """{"k:{\"name\":":{}}""",
            """{"k:[1]":{}}""",
            """{"k:{}":{}}""",
            """{"v:not json":{}}""",
            """{"i:-1":{}}""",
            """{"i:1x":{}}""",
            """{"i:9999999999":{}}""",
            """{"k:{\"a\":1,\"b\":2}":{},"k:{\"b\":2,\"a\":1}":{}}""",
            """[]""",
            """"text"""",
            """{"f:a":{"kubekmp.io/truncated":"depth"}}""",
        )
        for (fields in malformed) {
            val entry = entryOf(fields)
            assertNull(entry.fields, fields)
            assertTrue(entry.fieldsUnreadable, fields)
            assertEquals("m", entry.manager)
        }
        // Another type is not read; an entry without fields has an empty set.
        assertTrue(entryOf("""{"f:a":{}}""", fieldsType = "FieldsV2").fieldsUnreadable)
        val none = ManagedFields.of(KubeObject.parse("""{"metadata":{"managedFields":[{"manager":"m"}]}}""")).single()
        assertEquals(FieldSet.EMPTY, none.fields)
        assertFalse(none.fieldsUnreadable)
        assertEquals(FieldSet.EMPTY, entryOf("{}").fields, "an empty set owns nothing")
        assertTrue(entryOf("{}").fields!!.isEmpty)
        // An item that is no object is an entry that says so.
        val odd = ManagedFields.of(KubeObject.parse("""{"metadata":{"managedFields":[1,null]}}"""))
        assertEquals(listOf(true, true), odd.map { it.fieldsUnreadable })
        // Unreadable entries own nothing, and the readable ones still answer.
        val mixed = KubeObject.parse(
            """{"data":{"a":"1"},"metadata":{"managedFields":[""" +
                """{"manager":"bad","fieldsType":"FieldsV1","fieldsV1":{"f:data":{"zz":{}}}},""" +
                """{"manager":"good","fieldsType":"FieldsV1","fieldsV1":{"f:data":{"f:a":{}}}}]}}""",
        )
        assertEquals(mapOf("good" to Coverage.FIELD), owners(mixed, "data", "a"))
    }

    @Test
    fun theDepthAndTheNodeBudgetHold() {
        fun nested(levels: Int): String = "{" + """"f:a":{""".repeat(levels) + "}".repeat(levels) + "}"
        assertNotNull(entryOf(nested(ManagedFields.MAX_DEPTH)).fields)
        assertNull(entryOf(nested(ManagedFields.MAX_DEPTH + 1)).fields)
        // The budget is per object: the first set takes almost all of it, the next one is unreadable.
        val wide = (1 until ManagedFields.MAX_NODES).joinToString(",", "{", "}") { """"f:k$it":{}""" }
        val obj = KubeObject.parse(
            """{"metadata":{"managedFields":[{"manager":"big","fieldsType":"FieldsV1","fieldsV1":$wide},""" +
                """{"manager":"next","fieldsType":"FieldsV1","fieldsV1":{"f:a":{}}}]}}""",
        )
        val (big, next) = ManagedFields.of(obj)
        assertEquals(ManagedFields.MAX_NODES, big.fields!!.size)
        assertTrue(next.fieldsUnreadable)
        val longKey = "f:" + "x".repeat(ManagedFields.MAX_ELEMENT_CHARS)
        assertNull(entryOf("""{"$longKey":{}}""").fields)
    }

    @Test
    fun randomSetsNeverThrow() {
        val random = Random(11)
        val keys = listOf(".", "f:a", "f:", "k:{\"name\":\"x\"}", "k:{", "v:1", "v:\"s\"", "v:", "i:0", "i:", "x", "", "f:b")
        fun tree(depth: Int): JsonElement = when {
            depth > 6 || random.nextInt(5) == 0 -> if (random.nextInt(8) == 0) JsonPrimitive(1) else JsonObject(emptyMap())
            else -> JsonObject(List(random.nextInt(0, 4)) { keys.random(random) to tree(depth + 1) }.toMap())
        }
        repeat(5_000) {
            val fields = tree(0)
            val obj = KubeObject(
                buildJsonObject {
                    put(
                        "metadata",
                        buildJsonObject {
                            put(
                                "managedFields",
                                JsonArray(
                                    listOf(
                                        buildJsonObject {
                                            put("manager", "m")
                                            put("fieldsType", "FieldsV1")
                                            put("fieldsV1", fields)
                                        },
                                    ),
                                ),
                            )
                        },
                    )
                    put("a", JsonArray(listOf(buildJsonObject { put("name", "x") }, JsonPrimitive(1), JsonNull)))
                },
            )
            val entry = ManagedFields.of(obj).single()
            assertEquals(entry.fields == null, entry.fieldsUnreadable)
            for (steps in listOf(path("a"), path("a", 0), path("a", 1, "b"), path("f"), path("a", 2))) {
                ManagedFields.owners(obj, steps)
                ManagedFields.listKeys(listOf(entry), steps, obj)
            }
            entry.fields?.members()?.forEach { FieldSet.format(it) }
        }
    }

    /**
     * The property of a set written by one manager for a whole object: every leaf of the object is owned by it, as
     * the field itself, or enclosed by an atomic list it owns. The objects are random trees of maps, keyed lists (items
     * with a `name`), sets of strings and atomic lists of numbers; the set is built the way the server writes it.
     */
    @Test
    fun everyLeafOfAnObjectMadeByOneManagerIsOwnedByIt() {
        val random = Random(3)
        repeat(300) {
            val spec = randomMap(random, depth = 0)
            val obj = KubeObject(buildJsonObject { put("spec", spec) })
            val fields = buildJsonObject { put("f:spec", setOf(spec)) }
            val withFields = KubeObject(
                JsonObject(
                    obj.raw +
                        (
                            "metadata" to
                                buildJsonObject {
                                    put(
                                        "managedFields",
                                        JsonArray(
                                            listOf(
                                                buildJsonObject {
                                                    put("manager", "one")
                                                    put("operation", "Apply")
                                                    put("fieldsType", "FieldsV1")
                                                    put("fieldsV1", fields)
                                                },
                                            ),
                                        ),
                                    )
                                }
                            ),
                ),
            )
            val leaves = ArrayList<Pair<List<PathStep>, Boolean>>()
            leavesOf(spec, listOf(PathStep.Field("spec")), inAtomic = false, leaves)
            for ((steps, enclosed) in leaves) {
                val found = ManagedFields.owners(withFields, steps)
                assertEquals(listOf("one"), found.map { it.entry.manager }, steps.toString())
                assertEquals(if (enclosed) Coverage.ENCLOSING else Coverage.FIELD, found.single().coverage, steps.toString())
            }
        }
    }

    private fun randomMap(random: Random, depth: Int): JsonObject = JsonObject(
        List(random.nextInt(1, 4)) { i ->
            val name = "f$i"
            val value: JsonElement = when (if (depth > 3) 0 else random.nextInt(5)) {
                0 -> JsonPrimitive("v${random.nextInt(100)}")
                1 -> randomMap(random, depth + 1)
                2 -> JsonArray(
                    List(random.nextInt(1, 4)) { j ->
                        JsonObject(randomMap(random, depth + 1) + ("name" to JsonPrimitive("item$j")))
                    },
                )
                3 -> JsonArray(List(random.nextInt(1, 4)) { j -> JsonPrimitive("s$j") })
                else -> JsonArray(List(random.nextInt(1, 4)) { j -> JsonPrimitive(j) })
            }
            "${kindPrefix(value)}$name" to value
        }.toMap(),
    )

    /** The list kind travels in the field name, as the schema would tell the server: `keyed_`, `set_` or `atomic_`. */
    private fun kindPrefix(value: JsonElement): String = when {
        value !is JsonArray -> ""
        value.first() is JsonObject -> "keyed_"
        (value.first() as JsonPrimitive).isString -> "set_"
        else -> "atomic_"
    }

    /** The `FieldsV1` a manager that set all of [value] owns, as the server writes it. */
    private fun setOf(value: JsonElement, name: String = ""): JsonObject = when {
        value is JsonObject -> JsonObject(value.entries.associate { (key, child) -> "f:$key" to setOf(child, key) })
        value is JsonArray && name.startsWith("keyed_") -> JsonObject(
            value.associate { item ->
                val key = buildJsonObject { put("name", (item as JsonObject)["name"]!!) }
                "k:$key" to JsonObject(mapOf("." to JsonObject(emptyMap())) + setOf(item).entries.associate { it.key to it.value })
            } + mapOf("." to JsonObject(emptyMap())),
        )
        value is JsonArray && name.startsWith("set_") -> JsonObject(
            value.associate {
                "v:$it" to JsonObject(emptyMap())
            } + mapOf("." to JsonObject(emptyMap())),
        )
        else -> JsonObject(emptyMap())
    }

    private fun leavesOf(value: JsonElement, at: List<PathStep>, inAtomic: Boolean, out: MutableList<Pair<List<PathStep>, Boolean>>) {
        when (value) {
            is JsonObject -> value.forEach { (key, child) -> leavesOf(child, at + PathStep.Field(key), inAtomic, out) }
            is JsonArray -> {
                val name = (at.last() as PathStep.Field).name
                value.forEachIndexed { index, item ->
                    leavesOf(item, at + PathStep.Index(index), inAtomic || name.startsWith("atomic_"), out)
                }
            }
            else -> out += at to inAtomic
        }
    }
}
