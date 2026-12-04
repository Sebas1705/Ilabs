package es.sebas1705.ilabs.npc

// Wildcard imports of the npc package and of the modules it builds on, plus kotlinx.serialization.json, as a consumer
// would write them. This file must compile without any import alias: the main package exposes only the library API
// (the fixture harness lives in `...npc.contract`), and no public name may clash with the other packages.
import es.sebas1705.ilabs.context.*
import es.sebas1705.ilabs.npc.*
import es.sebas1705.ilabs.providers.*
import es.sebas1705.ilabs.rag.*
import es.sebas1705.ilabs.structured.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals

class WildcardImportsTest {
    @Test
    fun npcAndItsDependenciesWildcardImportsDoNotClash() = runTest {
        val spec: NpcSpec = validateSpec(Json.parseToJsonElement(
            """{"id": "s", "name": "S", "persona": "P.", "disposition": {"start": 0, "min": 0, "max": 0}, "facts": [],
               "actions": [], "reactions": [], "guards": [], "fallbacks": ["..."]}""",
        ))
        val state: NpcState = initialState(spec)
        val provider: Provider = MockProvider("m", listOf(ScriptEntry(response = """{"say": "Hi."}""")))
        val turn: TurnResult = takeTurn(spec, state, "Hello", provider, TurnOptions(maxRepairs = 0))
        assertEquals(TurnSource.MODEL, turn.source)
        val scenario: ScenarioResult = runScenario(spec, emptyList(), provider)
        assertEquals(0, scenario.summary.turns)
        assertEquals(true, phraseMatches("hi", "HI!"))
        assertEquals(listOf("hi"), tokenize("Hi"))
        assertEquals(1, estimateTokens("Hi"))
        assertEquals(JsonPrimitive("object"), SAY_SCHEMA["type"])
        assertEquals(NpcErrorKind.INVALID_SPEC.wire, NpcException(NpcErrorKind.INVALID_SPEC, "x").kind.wire)
        val parsed: JsonElement? = parseStrict("{}")
        assertEquals(JsonObject(emptyMap()), parsed)
        val fact: Fact = Fact("f", "Text.")
        val action: Action = Action("a", "Do.")
        val reaction: Reaction = Reaction("r", listOf("hi"))
        val guard: Guard = Guard("g", listOf("hi"), Condition())
        val memory: Memory = Memory(1, "x", 1)
        assertEquals(listOf("f", "a", "r", "g"), listOf(fact.id, action.id, reaction.id, guard.id))
        assertEquals(1, memory.turn)
        assertEquals(TurnReason.GUARDED.wire, "guarded")
        assertEquals(Effects(), Effects(null, null, null, null, null))
        assertEquals(MemorySpec("x", 1), MemorySpec("x", 1))
        assertEquals(Disposition(0, 0, 0), spec.disposition)
        assertEquals(ScenarioSummary(0, 0, 0, 0, emptyMap(), false), scenario.summary)
    }
}
