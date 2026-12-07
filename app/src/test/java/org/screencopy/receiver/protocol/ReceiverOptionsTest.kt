package org.screencopy.receiver.protocol

import dev.screencopy.sender.Settings
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ReceiverOptionsTest {
    private fun json(raw: String) = StrictJson.decode(raw.toByteArray())
    private val implemented = ReceiverOptionProtocol.IMPLEMENTED

    @Test fun optionalFeaturesPreserveArbitraryIdsButOnlyNegotiateUnderstoodCurrentSubset() {
        assertTrue(OptionalFeatureProtocol.supported(json("{}")).isEmpty())
        assertTrue(OptionalFeatureProtocol.supported(json(
            """{"optionalFeatures":{"version":2,"supported":["future.feature.v1"]}}""")).isEmpty())
        val names = OptionalFeatureProtocol.DIAGNOSTIC_VIDEO_DROP_POINTS.toList()
        val first = setOf(names[0], names[1])
        val second = setOf(names[1], names[2])
        val offered = OptionalFeatureProtocol.apply(JSONObject(), first + "future.feature.v1")
        assertEquals(first + "future.feature.v1", OptionalFeatureProtocol.supported(offered))
        assertEquals(first, OptionalFeatureProtocol.intersect(offered, first + second))
        assertEquals(second, OptionalFeatureProtocol.intersect(
            OptionalFeatureProtocol.apply(JSONObject(), second), first + second))
        val mismatched = setOf(names[0].uppercase(java.util.Locale.ROOT),
            names[0].removeSuffix(".v1") + ".v2")
        assertTrue(OptionalFeatureProtocol.intersect(
            OptionalFeatureProtocol.apply(JSONObject(), mismatched), first + second).isEmpty())
        val accepted = OptionalFeatureProtocol.apply(JSONObject(), second + "future.feature.v1")
        assertEquals(setOf(names[1]), OptionalFeatureProtocol.intersect(accepted, first))
        assertTrue(OptionalFeatureProtocol.intersect(accepted, emptySet()).isEmpty())
        assertTrue(OptionalFeatureProtocol.intersect(JSONObject(), first).isEmpty())
        assertFalse(OptionalFeatureProtocol.apply(JSONObject(), emptySet()).has("optionalFeatures"))
        OptionalFeatureProtocol.apply(offered, emptySet())
        assertFalse(offered.has("optionalFeatures"))
        assertTrue(OptionalFeatureProtocol.supported(offered).isEmpty())
        val audio = OptionalFeatureProtocol.DIAGNOSTIC_AUDIO_DROP_POINTS
        val inspect = OptionalFeatureProtocol.DIAGNOSTIC_ISOLATION_INSPECT
        val audioOffer = OptionalFeatureProtocol.apply(JSONObject(), audio + inspect + "future.feature.v1")
        assertEquals(audio + inspect, OptionalFeatureProtocol.intersect(audioOffer,
            OptionalFeatureProtocol.DIAGNOSTIC_FEATURES))
        assertEquals(setOf(inspect), OptionalFeatureProtocol.intersect(audioOffer, setOf(inspect)))
        assertTrue(OptionalFeatureProtocol.intersect(audioOffer, emptySet()).isEmpty())
    }

    @Test fun optionalFeatureMalformedEnvelopesFailEvenForFutureRevisions() {
        val invalid = listOf(
            """{"optionalFeatures":null}""",
            """{"optionalFeatures":[]}""",
            """{"optionalFeatures":{"version":1}}""",
            """{"optionalFeatures":{"version":0,"supported":[]}}""",
            """{"optionalFeatures":{"version":-1,"supported":[]}}""",
            """{"optionalFeatures":{"version":1.0,"supported":[]}}""",
            """{"optionalFeatures":{"version":1e0,"supported":[]}}""",
            """{"optionalFeatures":{"version":"1","supported":[]}}""",
            """{"optionalFeatures":{"version":2147483648,"supported":[]}}""",
            """{"optionalFeatures":{"version":2,"supported":["same","same"]}}""",
            """{"optionalFeatures":{"version":2,"supported":[true]}}""",
            """{"optionalFeatures":{"version":2,"supported":[""]}}""",
            """{"optionalFeatures":{"version":2,"supported":["\u0001"]}}""",
            """{"optionalFeatures":{"version":1,"supported":[]},"optionalFeatures":{"version":1,"supported":[]}}""",
            """{"optionalFeatures":{"version":2,"version":2,"supported":[]}}"""
        )
        invalid.forEach { raw ->
            val error = assertThrows(raw, ProtocolException::class.java) {
                OptionalFeatureProtocol.supported(json(raw))
            }
            assertEquals("PROTOCOL", error.code)
        }
    }

    @Test fun optionalFeatureOriginalUtf8AndMemberNameBoundsApplyToFutureRevisions() {
        val prefix = """{"version":2,"supported":[],"future":""""
        val atLimit = prefix + "a".repeat(2048 - prefix.toByteArray().size - 2) + "\"}"
        assertEquals(2048, atLimit.toByteArray().size)
        assertTrue(OptionalFeatureProtocol.supported(json("""{"optionalFeatures":$atLimit}""")).isEmpty())
        for (envelope in listOf(atLimit.dropLast(1) + " }",
            atLimit.replace("aaaa", "\u00e9\u00e9\u00e9\u00e9"))) {
            assertThrows(ProtocolException::class.java) {
                OptionalFeatureProtocol.supported(json("""{"optionalFeatures":$envelope}"""))
            }
        }
        for ((nameCount, memberCount) in listOf(16 to 16, 17 to 2, 0 to 17)) {
            val names = (0 until nameCount).joinToString(",") { "\"future$it\"" }
            val members = (0 until memberCount - 2).joinToString("") { ",\"future$it\":null" }
            val raw = """{"optionalFeatures":{"version":2,"supported":[$names]$members}}"""
            if (nameCount <= 16 && memberCount <= 16) assertTrue(OptionalFeatureProtocol.supported(json(raw)).isEmpty())
            else assertThrows(ProtocolException::class.java) { OptionalFeatureProtocol.supported(json(raw)) }
        }
        for (name in listOf("a".repeat(64), "a".repeat(65), "\u007f")) {
            val root = JSONObject().put("optionalFeatures", JSONObject().put("version", 1)
                .put("supported", org.json.JSONArray().put(name)))
            val member = JSONObject().put("optionalFeatures", JSONObject().put("version", 2)
                .put("supported", org.json.JSONArray()).put(name, JSONObject.NULL))
            if (name.length == 64) {
                assertEquals(setOf(name), OptionalFeatureProtocol.supported(root))
                assertTrue(OptionalFeatureProtocol.supported(member).isEmpty())
            } else {
                assertThrows(ProtocolException::class.java) { OptionalFeatureProtocol.supported(root) }
                assertThrows(ProtocolException::class.java) { OptionalFeatureProtocol.supported(member) }
            }
        }
    }

    @Test fun windowsRawFixturesPreserveRevisionBooleanDuplicateAndFutureRules() {
        val fixture = javaClass.getResourceAsStream("/receiver-options.json")!!.use { StrictJson.decode(it.readBytes()) }
        for (group in listOf("capabilities", "selections")) {
            val cases = fixture.getJSONArray(group)
            repeat(cases.length()) { index ->
                val case = cases.getJSONObject(index)
                val root = json(case.getString("json"))
                if (group == "capabilities")
                    assertEquals(case.getBoolean("enabled"), ReceiverOptionProtocol.capabilities(root).playbackStats)
                else {
                    assertEquals(case.getBoolean("enabled"), ReceiverOptionProtocol.selection(root, implemented).playbackStats)
                    assertFalse(ReceiverOptionProtocol.selection(root, ReceiverOptionCapabilities()).playbackStats)
                }
            }
        }
        for (group in listOf("invalidCapabilities", "invalidSelections")) {
            val cases = fixture.getJSONArray(group)
            repeat(cases.length()) { index ->
                assertThrows(cases.getString(index), ProtocolException::class.java) {
                    val root = json(cases.getString(index))
                    if (group == "invalidCapabilities") ReceiverOptionProtocol.capabilities(root)
                    else ReceiverOptionProtocol.selection(root, ReceiverOptionCapabilities())
                }
            }
        }
    }

    @Test fun exactUtf8EnvelopeBoundsIncludeWhitespaceAndUnknownMembers() {
        val prefix = """{"version":1,"supported":[],"future":""""
        val atLimit = prefix + "a".repeat(2048 - prefix.toByteArray().size - 2) + "\"}"
        assertEquals(2048, atLimit.toByteArray().size)
        assertFalse(ReceiverOptionProtocol.capabilities(json("""{"receiverOptions":$atLimit}""")).playbackStats)
        for (envelope in listOf(atLimit.dropLast(1) + " }", atLimit.replace("aaaa", "éééé"))) {
            assertThrows(ProtocolException::class.java) {
                ReceiverOptionProtocol.capabilities(json("""{"receiverOptions":$envelope}"""))
            }
        }
        for (count in listOf(16, 17)) {
            val names = (0 until count).joinToString(",") { "\"f$it\"" }
            val members = (0 until count - 2).joinToString("") { ",\"f$it\":null" }
            val raw = """{"receiverOptions":{"version":1,"supported":[$names]$members}}"""
            if (count == 16) assertFalse(ReceiverOptionProtocol.capabilities(json(raw)).playbackStats)
            else assertThrows(ProtocolException::class.java) { ReceiverOptionProtocol.capabilities(json(raw)) }
        }
        for (name in listOf("a".repeat(65), "\u0001")) {
            val root = JSONObject().put("receiverOptions", JSONObject().put("version", 1)
                .put("supported", org.json.JSONArray().put(name)))
            assertThrows(ProtocolException::class.java) { ReceiverOptionProtocol.capabilities(root) }
        }
    }

    @Test fun savedBooleanIsStrictDefaultOffAndNeverImplicitlySent() {
        val original = Settings()
        assertFalse(original.showPlaybackStatistics)
        original.showPlaybackStatistics = true
        val restored = Settings.from(original.saved())
        assertTrue(restored.showPlaybackStatistics)
        assertFalse(restored.request().has("receiverOptions"))
        assertFalse(restored.request().has("ShowPlaybackStatistics"))
        for (value in listOf(1, "true", JSONObject.NULL)) {
            assertThrows(IllegalArgumentException::class.java) {
                Settings.from(original.saved().put("ShowPlaybackStatistics", value))
            }
        }
        assertTrue(ReceiverOptionProtocol.apply(restored.request(), implemented.select(true))
            .getJSONObject("receiverOptions").getBoolean("playbackStats"))
        assertFalse(ReceiverOptionProtocol.apply(restored.request(), implemented.select(false)).has("receiverOptions"))
        assertFalse(ReceiverOptionProtocol.apply(restored.request(), ReceiverOptionCapabilities().select(true)).has("receiverOptions"))
    }
}
