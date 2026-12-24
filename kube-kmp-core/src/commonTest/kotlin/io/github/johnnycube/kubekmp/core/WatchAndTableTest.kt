package io.github.johnnycube.kubekmp.core

import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WatchEventsTest {
    private fun pod(name: String, version: String) =
        """{"apiVersion":"v1","kind":"Pod","metadata":{"name":"$name","namespace":"shop","resourceVersion":"$version"}}"""

    @Test
    fun parsesObjectEvents() {
        val added = WatchEvents.parseLine("""{"type":"ADDED","object":${pod("a", "1")}}""")
        val event = assertIs<WatchEvent.Added<KubeObject>>(assertIs<WatchFrame.Event<KubeObject>>(added).event)
        assertEquals("a", event.obj.name)
        val modified = WatchEvents.parseLine("""{"type":"MODIFIED","object":${pod("a", "2")}}""")
        assertIs<WatchEvent.Modified<KubeObject>>(WatchEvents.eventOrThrow(modified))
        val deleted = WatchEvents.parseLine("""{"type":"DELETED","object":${pod("a", "3")}}""")
        assertIs<WatchEvent.Deleted<KubeObject>>(WatchEvents.eventOrThrow(deleted))
    }

    @Test
    fun bookmarksKeepTheInitialEventsEndAnnotation() {
        val plain = WatchEvents.parseLine("""{"type":"BOOKMARK","object":{"kind":"Pod","metadata":{"resourceVersion":"99"}}}""")
        assertEquals(WatchFrame.Event(WatchEvent.Bookmark("99")), plain)
        val end = WatchEvents.parseLine(
            """{"type":"BOOKMARK","object":{"kind":"Pod","metadata":{"resourceVersion":"100",""" +
                """"annotations":{"k8s.io/initial-events-end":"true"}}}}""",
        )
        assertEquals(WatchFrame.Event(WatchEvent.Bookmark("100", initialEventsEnd = true)), end)
        assertEquals(WatchFrame.Skipped("BOOKMARK"), WatchEvents.parseLine("""{"type":"BOOKMARK","object":{"metadata":{}}}"""))
    }

    @Test
    fun unknownFramesAreSkippedNotFatal() {
        assertEquals(WatchFrame.Skipped("NOPE"), WatchEvents.parseLine("""{"type":"NOPE","object":{}}"""))
        assertEquals(WatchFrame.Skipped(null), WatchEvents.parseLine("""{"object":{}}"""))
        assertEquals(WatchFrame.Skipped("ADDED"), WatchEvents.parseLine("""{"type":"ADDED"}"""))
        assertEquals(WatchFrame.Skipped(null), WatchEvents.parseLine("""[1]"""))
        assertNull(WatchEvents.eventOrThrow(WatchEvents.parseLine("""{"type":"NOPE","object":{}}""")))
    }

    @Test
    fun errorFramesFailWithTypedApiException() {
        val line = """{"type":"ERROR","object":{"kind":"Status","code":410,"reason":"Expired","message":"too old"}}"""
        val frame = WatchEvents.parseLine(line)
        assertIs<WatchFrame.Error>(frame)
        val error = assertFailsWith<KubeException.Api> { WatchEvents.eventOrThrow(frame) }
        assertTrue(error.isGone)
    }

    @Test
    fun brokenLinesAreDecodeErrors() {
        assertFailsWith<KubeException.Decode> { WatchEvents.parseLine("""{"type":"ADDED","object":""") }
    }
}

class TableTest {
    private val tableJson = """
        {
          "kind": "Table",
          "apiVersion": "meta.k8s.io/v1",
          "metadata": {"resourceVersion": "77", "continue": "", "remainingItemCount": 3},
          "columnDefinitions": [
            {"name": "Name", "type": "string", "format": "name", "priority": 0},
            {"name": "Ready", "type": "string"},
            {"name": "Node", "type": "string", "priority": 1}
          ],
          "rows": [
            {"cells": ["api-1", "1/1", "pi-4"],
             "object": {"kind": "PartialObjectMetadata", "metadata": {"name": "api-1", "namespace": "shop"}}}
          ]
        }
    """.trimIndent()

    @Test
    fun parsesTable() {
        val table = KubeTable.fromJson(KubeJson.parseObject(tableJson))
        assertEquals(listOf("Name", "Ready", "Node"), table.columns.map { it.name })
        assertEquals(1, table.columns[2].priority)
        assertEquals(ObjectKey("shop", "api-1"), table.rows.single().key)
        assertEquals("77", table.resourceVersion)
        assertNull(table.continueToken)
        assertEquals(3L, table.remainingItemCount)
        assertTrue(table.serverRendered)
    }

    @Test
    fun plainListAnswerBecomesASynthesizedTable() {
        val list = """
            {"kind":"PodMetricsList","metadata":{"resourceVersion":"5","continue":"next"},
             "items":[{"metadata":{"name":"a","namespace":"shop","creationTimestamp":"2026-12-01T10:00:00Z"}},"junk"]}
        """.trimIndent()
        val table = KubeTable.fromTableOrList(KubeJson.parseObject(list))
        assertFalse(table.serverRendered)
        assertEquals(KubeTable.SYNTHESIZED_COLUMNS, table.columns)
        assertFalse((KubeTable.SYNTHESIZED_COLUMNS as Any) is MutableList<*>, "one list for the whole process")
        assertEquals(listOf(JsonPrimitive("a"), JsonPrimitive("2026-12-01T10:00:00Z")), table.rows.single().cells)
        assertEquals("next", table.continueToken)
        assertFailsWith<KubeException.Decode> { KubeTable.fromTableOrList(KubeJson.parseObject("""{"kind":"Pod"}""")) }
        assertFailsWith<KubeException.Decode> { KubeTable.fromJson(KubeJson.parseObject("""{"kind":"PodList"}""")) }
    }

    @Test
    fun tableWatchCarriesColumnsForwardAndSlimsObjects() {
        val decoder = TableWatchDecoder()
        val first = decoder.decode(
            """{"type":"ADDED","object":{"kind":"Table","columnDefinitions":[{"name":"Name","type":"string"}],
               "rows":[{"cells":["a"],"object":{"metadata":{"name":"a","namespace":"s","resourceVersion":"1","managedFields":[{}]}}}]}}"""
                .replace("\n", ""),
        )
        assertEquals(listOf("Name"), first.single().columns.map { it.name })
        val second = decoder.decode(
            """{"type":"MODIFIED","object":{"kind":"Table","columnDefinitions":null,
               "rows":[{"cells":["a"],"object":{"metadata":{"name":"a","namespace":"s","resourceVersion":"2"}}}]}}""".replace("\n", ""),
        ).single()
        assertEquals(listOf("Name"), second.columns.map { it.name })
        val modified = assertIs<WatchEvent.Modified<TableRow>>(second.event)
        assertEquals("2", modified.obj.obj?.resourceVersion)
        val firstRow = assertIs<WatchEvent.Added<TableRow>>(first.single().event).obj
        assertNull(firstRow.obj?.objectAt("metadata")?.get("managedFields"))
    }

    @Test
    fun tableWatchBookmarksErrorsAndUnknownTypes() {
        val decoder = TableWatchDecoder()
        val bookmark = decoder.decode(
            """{"type":"BOOKMARK","object":{"kind":"Table","metadata":{"resourceVersion":"9",""" +
                """"annotations":{"k8s.io/initial-events-end":"true"}}}}""",
        ).single()
        assertEquals(WatchEvent.Bookmark("9", initialEventsEnd = true), bookmark.event)
        val rowBookmark = decoder.decode(
            """{"type":"BOOKMARK","object":{"kind":"Table","metadata":{},""" +
                """"rows":[{"cells":[],"object":{"metadata":{"resourceVersion":"10"}}}]}}""",
        ).single()
        assertEquals(WatchEvent.Bookmark("10"), rowBookmark.event)
        // The end of a WatchList in Table form as k3s 1.37 sends it: the Table has a resource version of its own, the
        // annotation is only on the row's object.
        val served = decoder.decode(
            """{"type":"BOOKMARK","object":{"kind":"Table","apiVersion":"meta.k8s.io/v1","metadata":{"resourceVersion":"115988"},""" +
                """"columnDefinitions":null,"rows":[{"cells":["",0,"<unknown>"],"object":{"kind":"ConfigMap",""" +
                """"apiVersion":"v1","metadata":{"resourceVersion":"115988","annotations":{"k8s.io/initial-events-end":"true"}}}}]}}""",
        ).single()
        assertEquals(WatchEvent.Bookmark("115988", initialEventsEnd = true), served.event)
        assertEquals(emptyList(), decoder.decode("""{"type":"SOMETHING","object":{}}"""))
        val error = assertFailsWith<KubeException.Api> { decoder.decode("""{"type":"ERROR","object":{"kind":"Status","code":403}}""") }
        assertTrue(error.isForbidden)
    }

    @Test
    fun tableWatchOfAServerWithoutTablesSynthesizesRows() {
        val event = TableWatchDecoder().decode("""{"type":"ADDED","object":{"kind":"Widget","metadata":{"name":"w"}}}""").single()
        assertFalse(event.serverRendered)
        assertEquals(KubeTable.SYNTHESIZED_COLUMNS, event.columns)
        assertEquals("w", assertIs<WatchEvent.Added<TableRow>>(event.event).obj.obj?.name)
    }
}
