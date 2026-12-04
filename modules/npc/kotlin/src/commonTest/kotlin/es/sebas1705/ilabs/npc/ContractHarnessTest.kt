package es.sebas1705.ilabs.npc

import es.sebas1705.ilabs.npc.contract.Fixture
import es.sebas1705.ilabs.npc.contract.checkOutcome
import es.sebas1705.ilabs.npc.contract.parseFixture
import es.sebas1705.ilabs.npc.contract.runFixture
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Tests of the fixture harness itself: it must fail when it should, not only pass on the real fixtures. */
class ContractHarnessTest {
    private val spec = """{"id": "s", "name": "S", "persona": "P.", "disposition": {"start": 0, "min": -5, "max": 5},
        "facts": [], "actions": [{"id": "wave", "description": "Wave."}], "reactions": [], "guards": [], "fallbacks": ["..."]}"""
    private val emptyState = """{"turn": 0, "disposition": 0, "flags": [], "items": [], "memories": [], "history": [], "used": [], "usedReactions": []}"""

    private fun fx(setup: String, expect: String, extra: String = "") =
        parseFixture("""{"name": "t", "setup": $setup, "expect": $expect$extra}""")

    private fun turnSetup(extra: String = "", provider: String = """{"script": [{"response": "{\"say\": \"Hi.\"}"}]}""") =
        """{"kind": "turn", "spec": $spec, "input": "Hello", "provider": $provider$extra}"""

    private suspend fun failures(f: Fixture): List<String> = checkOutcome(f, runFixture(f))

    private suspend fun invalidMessage(f: Fixture): String {
        val e = assertFailsWith<IllegalStateException> { runFixture(f) }
        return e.message ?: ""
    }

    private val prompt = listOf(
        "You are S. P.", PROMPT_REPLY_LINE.replace("\"", "\\\""), "Disposition toward the player: 0 (from -5 to 5).", "Facts you know:", "- nothing",
        "Things you remember:", "- nothing", "Actions you may take:", "- wave: Wave.",
    ).joinToString("\\n")

    private val turnExpect = """{"result": {"say": "Hi.", "action": null, "requestedAction": null, "source": "model", "reactions": [],
        "attempts": 1, "prompt": "$prompt", "state": {"turn": 1, "disposition": 0, "flags": [], "items": [], "memories": [],
        "history": [{"role": "user", "content": "Hello"}, {"role": "assistant", "content": "Hi."}], "used": [], "usedReactions": []}},
        "request": [{"role": "system", "content": "$prompt"}, {"role": "user", "content": "Hello"}]}"""

    @Test
    fun correctFixturesPassAndWrongOnesFail() = runTest {
        assertEquals(emptyList(), failures(fx("""{"kind": "match", "phrase": "señora", "text": "SENORA"}""", """{"matches": true}""")))
        assertEquals(1, failures(fx("""{"kind": "match", "phrase": "señora", "text": "SENORA"}""", """{"matches": false}""")).size)
        assertEquals(emptyList(), failures(fx("""{"kind": "spec", "spec": $spec}""", """{"valid": true}""")))
        // an expected error that did not happen, and the reverse: the missing and the unexpected key are both reported
        assertEquals(2, failures(fx("""{"kind": "spec", "spec": $spec}""", """{"error": {"kind": "invalid_spec"}}""")).size)
        assertEquals(2, failures(fx("""{"kind": "spec", "spec": 3}""", """{"valid": true}""")).size)
        assertEquals(emptyList(), failures(fx("""{"kind": "spec", "spec": 3}""", """{"error": {"kind": "invalid_spec"}}""")))
        assertEquals(emptyList(), failures(fx(turnSetup(), turnExpect)))
    }

    @Test
    fun everyDifferenceIsReported() = runTest {
        // an extra key, a missing key, a wrong string, a wrong number and a wrong list order all fail
        val variants = listOf(
            turnExpect.replace("\"source\": \"model\",", "\"source\": \"model\", \"reason\": \"guarded\","),
            turnExpect.replace("\"reactions\": [],", ""),
            turnExpect.replace("\"say\": \"Hi.\"", "\"say\": \"Hi\""),
            turnExpect.replace("\"turn\": 1", "\"turn\": 2"),
            turnExpect.replace("\"action\": null", "\"action\": \"null\""),
            turnExpect.replace("\"attempts\": 1", "\"attempts\": true"),
            turnExpect.replace("{\"role\": \"user\", \"content\": \"Hello\"}, {\"role\": \"assistant\", \"content\": \"Hi.\"}", "{\"role\": \"assistant\", \"content\": \"Hi.\"}, {\"role\": \"user\", \"content\": \"Hello\"}"),
        )
        for (v in variants) {
            assertTrue(v != turnExpect)
            assertTrue(failures(fx(turnSetup(), v)).isNotEmpty(), v)
        }
        // numbers compare by value
        assertEquals(emptyList(), failures(fx(turnSetup(), turnExpect.replace("\"attempts\": 1", "\"attempts\": 1.0"))))
    }

    @Test
    fun errorExpectationsCarryTheCallCount() = runTest {
        val setup = turnSetup().replace("\"input\": \"Hello\"", "\"input\": \" \"")
        assertEquals(emptyList(), failures(fx(setup, """{"error": {"kind": "invalid_input"}, "calls": 0}""")))
        assertEquals(1, failures(fx(setup, """{"error": {"kind": "invalid_input"}, "calls": 1}""")).size)
        assertEquals(2, failures(fx(setup, """{"error": {"kind": "invalid_spec"}, "calls": 1}""")).size)
    }

    @Test
    fun malformedFixtures() = runTest {
        val cases = listOf(
            "[]" to "invalid fixture: wrong type: fixture",
            """{"name": "t", "setup": {"kind": "match", "phrase": "a", "text": "a"}, "expect": {"matches": true}, "extra": 1}""" to "invalid fixture: unknown key: extra",
            """{"name": "t", "setup": {"kind": "match", "phrase": "a", "text": "a"}}""" to "invalid fixture: missing key: expect",
            """{"name": 3, "setup": {"kind": "match", "phrase": "a", "text": "a"}, "expect": {"matches": true}}""" to "invalid fixture: wrong type: name",
            """{"name": "t", "setup": [], "expect": {}}""" to "invalid fixture: wrong type: setup",
            """{"name": "t", "setup": {"kind": "bogus"}, "expect": {}}""" to "invalid fixture: unknown setup kind: bogus",
            """{"name": "t", "setup": {"kind": "constructor"}, "expect": {}}""" to "invalid fixture: unknown setup kind: constructor",
            """{"name": "t", "setup": {"kind": "__proto__"}, "expect": {}}""" to "invalid fixture: unknown setup kind: __proto__",
            """{"name": "t", "setup": {"spec": {}}, "expect": {}}""" to "invalid fixture: missing key: kind",
            """{"name": "t", "setup": {"kind": 1}, "expect": {}}""" to "invalid fixture: wrong type: kind",
            """{"name": "t", "setup": {"kind": "match", "phrase": "a", "text": "a", "extra": 1}, "expect": {}}""" to "invalid fixture: unknown key: extra",
            """{"name": "t", "setup": {"kind": "match", "phrase": "a"}, "expect": {}}""" to "invalid fixture: missing key: text",
            """{"name": "t", "setup": {"kind": "match", "phrase": 1, "text": "a"}, "expect": {}}""" to "invalid fixture: wrong type: phrase",
            """{"name": "t", "setup": {"kind": "match", "phrase": "a", "text": "a"}, "expect": {"valid": true}}""" to "invalid fixture: expect has neither the keys of its kind nor error",
            """{"name": "t", "setup": {"kind": "match", "phrase": "a", "text": "a"}, "expect": {"matches": true, "extra": 1}}""" to "invalid fixture: unknown key: extra",
            """{"name": "t", "setup": {"kind": "spec", "spec": {}}, "expect": {"error": {"kind": "invalid_options"}}}""" to "invalid fixture: wrong type: kind",
            """{"name": "t", "setup": {"kind": "spec", "spec": {}}, "expect": {"error": {"kind": "invalid_spec"}, "calls": 0}}""" to "invalid fixture: unknown key: calls",
            """{"name": "t", "setup": ${turnSetup()}, "expect": {"error": {"kind": "invalid_input"}}}""" to "invalid fixture: missing key: calls",
            """{"name": "t", "setup": ${turnSetup()}, "expect": {"error": {"kind": "invalid_input"}, "calls": 0.5}}""" to "invalid fixture: wrong type: calls",
            """{"name": "t", "setup": ${turnSetup(provider = """{"script": [{"response": "x"}, {}]}""")}, "expect": {}}""" to
                "invalid fixture: script entry 2 of provider mock has neither response nor error",
            """{"name": "t", "setup": ${turnSetup(provider = """{"script": [{"error": {"kind": "boom"}}]}""")}, "expect": {}}""" to
                "invalid fixture: unknown provider error kind: boom",
            """{"name": "t", "setup": ${turnSetup(provider = """{"script": [{"error": {"kind": "timeout", "retryAfterMs": "1"}}]}""")}, "expect": {}}""" to
                "invalid fixture: wrong type: retryAfterMs",
            """{"name": "t", "setup": ${turnSetup(provider = """{"script": [{"response": 1}]}""")}, "expect": {}}""" to "invalid fixture: wrong type: response",
            """{"name": "t", "setup": ${turnSetup(provider = """{"script": {}}""")}, "expect": {}}""" to "invalid fixture: wrong type: script",
            """{"name": "t", "setup": ${turnSetup(provider = """{"script": [], "id": "x"}""")}, "expect": {}}""" to "invalid fixture: unknown key: id",
            """{"name": "t", "setup": ${turnSetup(""", "options": {"memoryMax": 1.5}""")}, "expect": {}}""" to "invalid fixture: wrong type: memoryMax",
            """{"name": "t", "setup": ${turnSetup(""", "options": {"temperature": 1}""")}, "expect": {}}""" to "invalid fixture: unknown key: temperature",
            """{"name": "t", "setup": ${turnSetup(""", "options": []""")}, "expect": {}}""" to "invalid fixture: wrong type: options",
            """{"name": "t", "setup": ${turnSetup(""", "state": ${emptyState.replace(", \"usedReactions\": []", "")}""")}, "expect": {}}""" to
                "invalid fixture: missing key: usedReactions",
            """{"name": "t", "setup": ${turnSetup(""", "state": ${emptyState.replace("\"history\": []", "\"history\": [{\"role\": \"tool\", \"content\": \"x\"}]")}""")}, "expect": {}}""" to
                "invalid fixture: wrong type: role",
            """{"name": "t", "setup": ${turnSetup(""", "state": ${emptyState.replace("\"turn\": 0", "\"turn\": -1")}""")}, "expect": {}}""" to
                "invalid fixture: wrong type: turn",
            """{"name": "t", "setup": ${turnSetup(""", "state": ${emptyState.replace("\"flags\": []", "\"flags\": [1]")}""")}, "expect": {}}""" to
                "invalid fixture: wrong type: flags",
            """{"name": "t", "setup": ${turnSetup(""", "state": ${emptyState.replace("\"memories\": []", "\"memories\": [{\"turn\": 1, \"text\": \"x\", \"importance\": 1, \"x\": 1}]")}""")}, "expect": {}}""" to
                "invalid fixture: unknown key: x",
            """{"name": "t", "setup": {"kind": "scenario", "spec": {}, "inputs": "Hi.", "provider": {"script": []}}, "expect": {}}""" to "invalid fixture: wrong type: inputs",
        )
        for ((json, message) in cases) assertEquals(message, invalidMessage(parseFixture(json)), json)
    }
}
