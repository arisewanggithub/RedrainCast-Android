package org.screencopy.receiver.protocol

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class StrictJsonTest {
    private fun bytes(value: String) = value.toByteArray(Charsets.UTF_8).size

    @Test fun trackedNestedValuesRetainTheirOwnOriginalUtf8Spans() {
        val nested = """{ "note" : "é" }"""
        val array = """[  $nested, "\u00e9" ]"""
        val objectText = """{ "value" : $array }"""
        val root = StrictJson.decode(" \n$objectText \t".toByteArray(Charsets.UTF_8),
            trackSizes = true, trackArraySizes = true)
        val values = root.getJSONArray("value")
        val child = values.getJSONObject(0)
        assertEquals(bytes(objectText), StrictJson.encodedSize(root))
        assertEquals(bytes(array), StrictJson.encodedSize(values))
        assertEquals(bytes(nested), StrictJson.encodedSize(child))
        child.put("later", "change")
        values.put(3)
        root.put("later", true)
        assertEquals(bytes(objectText), StrictJson.encodedSize(root))
        assertEquals(bytes(array), StrictJson.encodedSize(values))
        assertEquals(bytes(nested), StrictJson.encodedSize(child))
    }

    @Test fun objectAndArrayTrackingFlagsAreIndependent() {
        val objectText = """{ "value" : [ { "a" : "é" } ] }"""
        val arrayText = """[ { "a" : "é" } ]"""
        val onlyObjects = StrictJson.decode(objectText.toByteArray(Charsets.UTF_8))
        val plainArray = onlyObjects.getJSONArray("value")
        assertEquals(bytes(objectText), StrictJson.encodedSize(onlyObjects))
        assertEquals(bytes(plainArray.toString()), StrictJson.encodedSize(plainArray))
        assertEquals(bytes("""{ "a" : "é" }"""), StrictJson.encodedSize(plainArray.getJSONObject(0)))

        val onlyArrays = StrictJson.decode(objectText.toByteArray(Charsets.UTF_8),
            trackSizes = false, trackArraySizes = true)
        val trackedArray = onlyArrays.getJSONArray("value")
        val plainObject = trackedArray.getJSONObject(0)
        assertEquals(bytes(onlyArrays.toString()), StrictJson.encodedSize(onlyArrays))
        assertEquals(bytes(arrayText), StrictJson.encodedSize(trackedArray))
        assertEquals(bytes(plainObject.toString()), StrictJson.encodedSize(plainObject))
    }

    @Test fun parallelDecodesKeepSizeMetadataWithTheirOwnTrees() {
        val executor = Executors.newFixedThreadPool(2)
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        try {
            val texts = listOf("""{"a":[1]}""", """{ "a" : [ 1 ] }""")
            val results = texts.map { text ->
                executor.submit<Pair<JSONObject, Int>> {
                    ready.countDown()
                    start.await()
                    val root = StrictJson.decode(text.toByteArray(Charsets.UTF_8), trackArraySizes = true)
                    root to bytes(text)
                }
            }
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            start.countDown()
            val decoded = results.map { it.get(2, TimeUnit.SECONDS) }
            assertEquals(decoded[0].second, StrictJson.encodedSize(decoded[0].first))
            assertEquals(decoded[1].second, StrictJson.encodedSize(decoded[1].first))
            assertEquals(bytes("[1]"), StrictJson.encodedSize(decoded[0].first.getJSONArray("a")))
            assertEquals(bytes("[ 1 ]"), StrictJson.encodedSize(decoded[1].first.getJSONArray("a")))
        } finally {
            start.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun slowUntrackedSerializationDoesNotBlockOtherDecodes() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            for (array in listOf(false, true)) {
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val slow = executor.submit<Int> {
                    if (array) StrictJson.encodedSize(object : JSONArray() {
                        override fun toString(): String {
                            entered.countDown()
                            release.await()
                            return "[]"
                        }
                    }) else StrictJson.encodedSize(object : JSONObject() {
                        override fun toString(): String {
                            entered.countDown()
                            release.await()
                            return "{}"
                        }
                    })
                }
                try {
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    val decoded = executor.submit<Int> {
                        val root = StrictJson.decode("""{ "a" : [ 1 ] }""".toByteArray(),
                            trackSizes = true, trackArraySizes = true)
                        if (array) StrictJson.encodedSize(root.getJSONArray("a")) else StrictJson.encodedSize(root)
                    }
                    assertEquals(if (array) bytes("[ 1 ]") else bytes("""{ "a" : [ 1 ] }"""),
                        decoded.get(2, TimeUnit.SECONDS).toInt())
                } finally {
                    release.countDown()
                }
                assertEquals(2, slow.get(2, TimeUnit.SECONDS).toInt())
            }
        } finally {
            executor.shutdownNow()
        }
    }
}
