package es.sebas1705.ilabs.npc

import es.sebas1705.ilabs.providers.ScriptEntry
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Hostile and capped inputs stay linear (generous bounds: they catch a quadratic path, not a slow machine). */
class PerformanceTest {
    private inline fun <T> timed(limitMs: Long, label: String, block: () -> T): T {
        val t0 = System.nanoTime()
        val r = block()
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(ms < limitMs, "$label took $ms ms")
        return r
    }

    @Test
    fun hostileRepliesOfOneMegabyte() = runTest {
        val big = 1_000_000
        val cases = listOf(
            "1 MB action string" to """{"say": "Hi.", "action": "${"a".repeat(big)}"}""",
            "1 MB of id-alphabet action" to """{"say": "Hi.", "action": "${"give_key".repeat(big / 8)}"}""",
            "1 MB of open brackets" to "[".repeat(big),
            "1 MB of open braces after a key" to """{"say": "Hi.", "action": ${"{".repeat(big)}""",
            "1 MB of nested arrays, closed" to """{"say": "Hi.", "action": ${"[".repeat(big / 2)}${"]".repeat(big / 2)}}""",
            "1 MB of fence lines" to "```json\n".repeat(big / 8),
            "1 MB of quotes and backslashes" to """{"say": "${"\\\"".repeat(big / 2)}"}""",
            "1 MB say" to """{"say": "${"word ".repeat(big / 5)}"}""",
        )
        for ((label, response) in cases) {
            val r = timed(3000, label) {
                takeTurn(KEEPER, initialState(KEEPER), "Thank you, what is the password?", mock(ScriptEntry(response), ScriptEntry(response)))
            }
            assertContains(listOf("Hi.", "Mara says nothing."), r.say, label)
        }
    }

    @Test
    fun aTenMegabyteInputIsRejectedFast() = runTest {
        val calls = mock()
        timed(1000, "10 MB input") {
            assertFailsWith<NpcException> { takeTurn(KEEPER, initialState(KEEPER), "a".repeat(10_000_000), calls) }
        }
    }

    @Test
    fun matchingIsLinearOnRepeatedPrefixes() {
        val text = "a ".repeat(200_000) + "b"
        timed(1000, "repeated prefix") {
            assertTrue(phraseMatches("a ".repeat(39) + "b", text))
            assertFalse(phraseMatches("a ".repeat(39) + "c", text))
            assertFalse(phraseMatches("a ".repeat(50_000) + "b", "a ".repeat(100_000)))
        }
    }

    @Test
    fun stripIsLinear() {
        val s = "a\u200B".repeat(500_000)
        assertEquals(500_000, timed(1000, "strip") { stripGuardIgnored(s) }.length)
    }

    @Test
    fun validatesQuicklyAtEveryCap() {
        fun phrases(word: String) = JsonArray(List(16) { JsonPrimitive("$word ".repeat(40)) })
        val base = KEEPER_JSON
        val spec = JsonObject(
            base + mapOf(
                "reactions" to buildJsonArray { repeat(32) { i -> add(buildJsonObject { put("id", "r$i"); put("phrases", phrases("ñ")) }) } },
                "guards" to buildJsonArray {
                    repeat(32) { i -> add(JsonObject(mapOf("id" to JsonPrimitive("g$i"), "phrases" to phrases("z"), "unless" to JsonObject(emptyMap())))) }
                },
                "fallbacks" to JsonArray(List(8) { JsonPrimitive("y ".repeat(200)) }),
            ),
        )
        timed(1000, "validateSpec at caps") { validateSpec(spec) }
        // a huge text is rejected after counting just past its cap
        val huge = JsonObject(base + ("persona" to JsonPrimitive("p".repeat(10_000_000))))
        timed(1000, "huge persona") { assertFailsWith<NpcException> { validateSpec(huge) } }
    }

    private companion object {
        val KEEPER_JSON: JsonObject = es.sebas1705.ilabs.structured.parseStrict(
            """{"id": "s", "name": "S", "persona": "P.", "disposition": {"start": 0, "min": 0, "max": 0},
               "facts": [], "actions": [], "reactions": [], "guards": [], "fallbacks": ["..."]}""",
        ) as JsonObject
    }
}
