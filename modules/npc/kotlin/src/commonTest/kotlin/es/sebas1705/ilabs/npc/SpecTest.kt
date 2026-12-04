package es.sebas1705.ilabs.npc

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class SpecTest {
    private val min = """
        {"id": "guard", "name": "Bo", "persona": "A quiet gate guard.", "disposition": {"start": -5, "min": -10, "max": 10},
         "facts": [], "actions": [], "reactions": [], "guards": [], "fallbacks": ["Bo shrugs."]}
    """.trimIndent()

    private fun minObject(): JsonObject = es.sebas1705.ilabs.structured.parseStrict(min) as JsonObject

    private fun with(key: String, value: JsonElement): JsonObject = JsonObject(minObject() + (key to value))

    private fun disposition(start: JsonElement, min: JsonElement = JsonPrimitive(-10), max: JsonElement = JsonPrimitive(10)) =
        with("disposition", JsonObject(mapOf("start" to start, "min" to min, "max" to max)))

    private fun assertInvalid(value: JsonElement) {
        val e = assertFailsWith<NpcException> { validateSpec(value) }
        assertEquals(NpcErrorKind.INVALID_SPEC, e.kind)
        assertTrue(e.message!!.startsWith("invalid_spec: "), e.message)
    }

    @Test
    fun returnsTheTypedSpec() {
        val spec = validateSpec(minObject())
        assertEquals(
            NpcSpec("guard", "Bo", "A quiet gate guard.", null, Disposition(-5, -10, 10), emptyList(), emptyList(), emptyList(), emptyList(), listOf("Bo shrugs.")),
            spec,
        )
    }

    @Test
    fun theStringOverloadParsesStrictly() {
        assertEquals(validateSpec(minObject()), validateSpec(min))
        for (bad in listOf("", "{", "{'id': 1}", "$min x", "[1,]")) {
            assertEquals(NpcErrorKind.INVALID_SPEC, assertFailsWith<NpcException> { validateSpec(bad) }.kind)
        }
    }

    @Test
    fun normalisesMinusZeroAndKeepsIntegralValues() {
        val spec = validateSpec(disposition(JsonUnquotedLiteral("-0"), JsonUnquotedLiteral("-1e1"), JsonPrimitive(2.0)))
        assertEquals(Disposition(0, -10, 2), spec.disposition)
        assertEquals(0, validateSpec(disposition(JsonPrimitive(-0.0))).disposition.start)
        // decided on the double value, as JSON.parse does
        assertEquals(1, validateSpec(disposition(JsonUnquotedLiteral("1.00000000000000001"))).disposition.start)
        assertEquals(0, validateSpec(disposition(JsonUnquotedLiteral("1e-400"))).disposition.start)
    }

    @Test
    fun rejectsValuesJsonCannotCarryAndPrimitivesThatAreNotNumbers() {
        for (bad in listOf(
            JsonPrimitive(Double.NaN), JsonPrimitive(Double.POSITIVE_INFINITY), JsonUnquotedLiteral("Infinity"),
            JsonUnquotedLiteral("0x1"), JsonUnquotedLiteral(" 1"), JsonUnquotedLiteral("1d"), JsonUnquotedLiteral("+1"),
            JsonUnquotedLiteral("01"), JsonUnquotedLiteral("1."), JsonUnquotedLiteral("1e400"), JsonPrimitive("1"),
            JsonPrimitive(true), JsonPrimitive(1.0000000000000002), JsonPrimitive(1.5),
        )) {
            assertInvalid(disposition(bad))
        }
    }

    @Test
    fun idsAndTextsAreJsonStringsNeverTheTextOfAnotherPrimitive() {
        assertInvalid(with("id", JsonPrimitive(5)))
        assertInvalid(with("id", JsonUnquotedLiteral("guard")))
        assertInvalid(with("name", JsonPrimitive(true)))
        assertInvalid(with("goalFlag", JsonPrimitive(true)))
        assertInvalid(with("fallbacks", JsonArray(listOf(JsonPrimitive(3)))))
        assertInvalid(with("facts", JsonArray(listOf(buildJsonObject { put("id", 1); put("text", "x") }))))
        assertEquals("true", validateSpec(with("goalFlag", JsonPrimitive("true"))).goalFlag)
    }

    @Test
    fun onceIsOnlyAJsonBoolean() {
        fun actions(once: JsonElement) = with(
            "actions",
            JsonArray(listOf(JsonObject(mapOf("id" to JsonPrimitive("wave"), "description" to JsonPrimitive("Wave."), "once" to once)))),
        )
        assertEquals(true, validateSpec(actions(JsonPrimitive(true))).actions.single().once)
        assertEquals(false, validateSpec(actions(JsonPrimitive(false))).actions.single().once)
        for (bad in listOf(JsonPrimitive("true"), JsonPrimitive(1), JsonUnquotedLiteral("yes"))) assertInvalid(actions(bad))
    }

    @Test
    fun capsCountCodePoints() {
        val emoji = "😀"
        assertEquals(emoji.repeat(80), validateSpec(with("name", JsonPrimitive(emoji.repeat(80)))).name)
        assertInvalid(with("name", JsonPrimitive(emoji.repeat(81))))
        // a lone surrogate is one code point
        assertEquals(80, validateSpec(with("name", JsonPrimitive("\uD83D".repeat(80)))).name.length)
        // NBSP is not JSON whitespace
        assertEquals("\u00A0", validateSpec(with("name", JsonPrimitive("\u00A0"))).name)
        assertInvalid(with("name", JsonPrimitive(" \t\n\r")))
    }

    @Test
    fun guardIgnoredCodePointsApplyToTheLinesTheRulesShow() {
        val guard = JsonArray(listOf(es.sebas1705.ilabs.structured.parseStrict("""{"id": "pw", "phrases": ["swordfish"], "unless": {}}""")!!))
        val withGuard = JsonObject(minObject() + ("guards" to guard))
        validateSpec(withGuard)
        assertInvalid(JsonObject(withGuard + ("fallbacks" to JsonArray(listOf(JsonPrimitive("sword\u200Bfish"))))))
        assertInvalid(JsonObject(withGuard + ("fallbacks" to JsonArray(listOf(JsonPrimitive("swordfish\uDB40\uDC01"))))))
        validateSpec(JsonObject(withGuard + ("fallbacks" to JsonArray(listOf(JsonPrimitive("sword fish"))))))
    }
}
