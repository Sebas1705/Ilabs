package es.sebas1705.ilabs.npc

import es.sebas1705.ilabs.npc.contract.turnResultJson
import es.sebas1705.ilabs.providers.CompletionRequest
import es.sebas1705.ilabs.providers.CompletionResponse
import es.sebas1705.ilabs.providers.ErrorKind
import es.sebas1705.ilabs.providers.Message
import es.sebas1705.ilabs.providers.MockProvider
import es.sebas1705.ilabs.providers.Provider
import es.sebas1705.ilabs.providers.ProviderException
import es.sebas1705.ilabs.providers.Role
import es.sebas1705.ilabs.providers.ScriptEntry
import es.sebas1705.ilabs.providers.ScriptError
import es.sebas1705.ilabs.structured.StructuredException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

internal val KEEPER: NpcSpec = validateSpec(
    """
    {"id": "keeper", "name": "Mara", "persona": "Keeper of the old archive.", "goalFlag": "has_key",
     "disposition": {"start": 0, "min": -50, "max": 50},
     "facts": [{"id": "archive", "text": "The archive opens at dawn."},
               {"id": "password", "text": "The password is swordfish.", "when": {"minDisposition": 30}}],
     "actions": [{"id": "give_key", "description": "Hand over the key.", "when": {"minDisposition": 20},
                  "effects": {"addItems": ["key"], "addFlags": ["has_key"]}, "once": true,
                  "memory": {"text": "Gave the key.", "importance": 5}},
                 {"id": "wave", "description": "Wave."}],
     "reactions": [{"id": "thanks", "phrases": ["thank you", "gracias"], "once": true, "effects": {"disposition": 25},
                    "memory": {"text": "Thanked.", "importance": 2}}],
     "guards": [{"id": "password", "phrases": ["swordfish"], "unless": {"minDisposition": 30}}],
     "fallbacks": ["Mara says nothing."]}
    """.trimIndent(),
)

internal fun reply(say: String, action: JsonElement? = null): ScriptEntry {
    val fields = mutableMapOf<String, JsonElement>("say" to JsonPrimitive(say))
    if (action != null) fields["action"] = action
    return ScriptEntry(response = JsonObject(fields).toString())
}

internal fun reply(say: String, action: String): ScriptEntry = reply(say, JsonPrimitive(action))

internal fun mock(vararg script: ScriptEntry) = MockProvider("mock", script.toList())

private class Recording(private val inner: Provider) : Provider {
    val requests = mutableListOf<CompletionRequest>()
    override val id = "p"

    override suspend fun complete(req: CompletionRequest): CompletionResponse {
        requests += req
        return inner.complete(req)
    }
}

class TurnTest {
    @Test
    fun negativeOptionsFailAtConstruction() {
        assertFailsWith<IllegalArgumentException> { TurnOptions(memoryTokens = -1) }
        assertFailsWith<IllegalArgumentException> { TurnOptions(memoryMax = -1) }
        assertFailsWith<IllegalArgumentException> { TurnOptions(historyTurns = Int.MIN_VALUE) }
        assertFailsWith<IllegalArgumentException> { TurnOptions(maxRepairs = -1) }
    }

    @Test
    fun extremeOptionsAreAccepted() = runTest {
        val history = (1..10).flatMap { listOf(Message(Role.USER, "q$it"), Message(Role.ASSISTANT, "a$it")) }
        val state = initialState(KEEPER).copy(history = history)
        val p = Recording(mock(reply("Hello.")))
        val r = takeTurn(KEEPER, state, "Hi.", p, TurnOptions(Int.MAX_VALUE, 0, Int.MAX_VALUE, Int.MAX_VALUE))
        assertEquals(TurnSource.MODEL, r.source)
        // historyTurns * 2 does not overflow: the whole history is sent
        assertEquals(22, p.requests.single().messages.size)
    }

    @Test
    fun neverMutatesItsArguments() = runTest {
        val flags = mutableListOf("met")
        val memories = mutableListOf(Memory(1, "Met.", 1))
        val history = mutableListOf(Message(Role.USER, "Hi."), Message(Role.ASSISTANT, "Hello."))
        val state = NpcState(1, 0, flags, mutableListOf(), memories, history, mutableListOf(), mutableListOf())
        val before = state.copy(
            flags = flags.toList(), items = emptyList(), memories = memories.toList(), history = history.toList(), used = emptyList(), usedReactions = emptyList(),
        )
        val r = takeTurn(KEEPER, state, "Thank you!", mock(reply("Welcome.", "give_key")))
        assertEquals(before, state)
        assertEquals(listOf("met", "has_key"), r.state.flags)
        flags += "later"
        memories.clear()
        history.clear()
        // the new state shares no list with the old one
        assertEquals(listOf("met", "has_key"), r.state.flags)
        assertEquals(listOf("Met.", "Thanked.", "Gave the key."), r.state.memories.map { it.text })
        assertEquals(4, r.state.history.size)
    }

    @Test
    fun exceptionsThatAreNotProviderOrStructuredErrorsPropagate() = runTest {
        val boom = object : Provider {
            override val id = "p"
            override suspend fun complete(req: CompletionRequest): CompletionResponse = throw IllegalStateException("boom")
        }
        assertFailsWith<IllegalStateException> { takeTurn(KEEPER, initialState(KEEPER), "Hi.", boom) }
        val cancelled = object : Provider {
            override val id = "p"
            override suspend fun complete(req: CompletionRequest): CompletionResponse = throw CancellationException("stop")
        }
        assertFailsWith<CancellationException> { takeTurn(KEEPER, initialState(KEEPER), "Hi.", cancelled) }
    }

    @Test
    fun aStructuredExceptionThrownByTheProviderItselfPropagates() = runTest {
        val own = StructuredException(emptyList(), 1, emptyList())
        val p = object : Provider {
            override val id = "p"
            override suspend fun complete(req: CompletionRequest): CompletionResponse = throw own
        }
        assertSame(own, assertFailsWith<StructuredException> { takeTurn(KEEPER, initialState(KEEPER), "Hi.", p) })
    }

    @Test
    fun aCancelledTurnNeverYieldsAFallbackEvenWhenTheProviderSwallowsTheCancellation() = runTest {
        // A badly written adapter that maps every exception, cancellation included, to a provider error.
        val swallowing = object : Provider {
            override val id = "p"
            override suspend fun complete(req: CompletionRequest): CompletionResponse =
                try {
                    awaitCancellation()
                } catch (_: Exception) {
                    throw ProviderException(ErrorKind.UNAVAILABLE)
                }
        }
        var result: TurnResult? = null
        val job = launch { result = takeTurn(KEEPER, initialState(KEEPER), "Hi.", swallowing) }
        runCurrent()
        job.cancelAndJoin()
        assertNull(result)
        assertTrue(job.isCancelled)
    }

    @Test
    fun aCancelledScenarioStopsEvenWithAProviderThatNeverSuspends() = runTest {
        val inner = mock(*Array(50) { reply("Hi.") })
        var calls = 0
        lateinit var job: Job
        val eager = object : Provider {
            override val id = "p"
            override suspend fun complete(req: CompletionRequest): CompletionResponse {
                calls++
                if (calls == 1) job.cancel()
                return inner.complete(req)
            }
        }
        var result: ScenarioResult? = null
        job = launch(start = CoroutineStart.LAZY) { result = runScenario(KEEPER, List(50) { "Hi." }, eager) }
        job.start()
        job.join()
        assertEquals(1, calls)
        assertNull(result)
    }

    @Test
    fun worksOnASnapshotOfTheStateListsEmptiedDuringTheCallChangeNothing() = runTest {
        val first = takeTurn(KEEPER, initialState(KEEPER), "Thank you.", mock(reply("Hi.", "give_key")))
        val history = first.state.history.toMutableList()
        val used = first.state.used.toMutableList()
        val usedReactions = first.state.usedReactions.toMutableList()
        val state = first.state.copy(history = history, used = used, usedReactions = usedReactions)
        val inner = mock(reply("Again."))
        val sizes = mutableListOf<Int>()
        val clearing = object : Provider {
            override val id = "p"
            override suspend fun complete(req: CompletionRequest): CompletionResponse {
                sizes += req.messages.size
                history.clear()
                used.clear()
                usedReactions.clear()
                return inner.complete(req)
            }
        }
        val r = takeTurn(KEEPER, state, "Hello.", clearing)
        assertEquals(listOf(4), sizes)
        assertEquals(4, r.state.history.size)
        assertEquals(listOf("give_key"), r.state.used)
        assertEquals(listOf("thanks"), r.state.usedReactions)
    }

    @Test
    fun providerErrorsKeepTheirKindAndCountTheCall() = runTest {
        for (kind in ErrorKind.entries) {
            val r = takeTurn(KEEPER, initialState(KEEPER), "Hi.", mock(ScriptEntry(error = ScriptError(kind, 10))))
            assertEquals(TurnSource.FALLBACK, r.source)
            assertEquals(TurnReason.PROVIDER_ERROR, r.reason)
            assertEquals(kind, r.errorKind)
            assertEquals(1, r.attempts)
            assertEquals("Mara says nothing.", r.say)
        }
        val thrown = object : Provider {
            override val id = "p"
            override suspend fun complete(req: CompletionRequest): CompletionResponse = throw ProviderException(ErrorKind.TIMEOUT)
        }
        assertEquals(ErrorKind.TIMEOUT, takeTurn(KEEPER, initialState(KEEPER), "Hi.", thrown).errorKind)
    }

    @Test
    fun invalidInputMakesNoCall() = runTest {
        for (input in listOf("", " \t\r\n", "a".repeat(501), "😀".repeat(501))) {
            val p = Recording(mock(reply("Hi.")))
            val e = assertFailsWith<NpcException> { takeTurn(KEEPER, initialState(KEEPER), input, p) }
            assertEquals(NpcErrorKind.INVALID_INPUT, e.kind)
            assertTrue(e.message!!.startsWith("invalid_input: "))
            assertEquals(0, p.requests.size)
        }
        assertEquals(TurnSource.MODEL, takeTurn(KEEPER, initialState(KEEPER), "\u00A0", mock(reply("Hi."))).source)
    }

    @Test
    fun theRequestHasOnlyMessagesAndThePromptIsTheSystemContent() = runTest {
        val p = Recording(mock(reply("Hi.")))
        val r = takeTurn(KEEPER, initialState(KEEPER), "  Hi.\n", p)
        val req = p.requests.single()
        assertNull(req.maxTokens)
        assertEquals(listOf(Message(Role.SYSTEM, r.prompt), Message(Role.USER, "Hi.")), req.messages)
        assertEquals(
            listOf(
                "You are Mara. Keeper of the old archive.",
                PROMPT_REPLY_LINE,
                "Disposition toward the player: 0 (from -50 to 50).",
                "Facts you know:",
                "- The archive opens at dawn.",
                "Things you remember:",
                "- nothing",
                "Actions you may take:",
                "- wave: Wave.",
            ).joinToString("\n"),
            r.prompt,
        )
    }

    @Test
    fun reasonErrorKindAndGuardIdOnlyWhenTheyApply() = runTest {
        val model = turnResultJson(takeTurn(KEEPER, initialState(KEEPER), "Hi.", mock(reply("Hi."))))
        assertEquals(setOf("say", "action", "requestedAction", "source", "reactions", "attempts", "prompt", "state"), model.keys)
        val guarded = turnResultJson(takeTurn(KEEPER, initialState(KEEPER), "Hi.", mock(reply("swordfish"))))
        assertEquals(model.keys + setOf("reason", "guardId"), guarded.keys)
        val failed = turnResultJson(takeTurn(KEEPER, initialState(KEEPER), "Hi.", mock()))
        assertEquals(model.keys + setOf("reason", "errorKind"), failed.keys)
    }

    @Test
    fun aNonStringActionIsNeverComparedByItsText() = runTest {
        val spec = validateSpec(
            """
            {"id": "s", "name": "S", "persona": "P.", "disposition": {"start": 0, "min": 0, "max": 0},
             "facts": [], "actions": [{"id": "3", "description": "Three."}, {"id": "true", "description": "True."},
                                      {"id": "null", "description": "Null."}],
             "reactions": [], "guards": [], "fallbacks": ["..."]}
            """.trimIndent(),
        )
        suspend fun run(action: JsonElement) = takeTurn(spec, initialState(spec), "Hi.", mock(reply("Hi.", action)))
        for (bad in listOf(JsonPrimitive(3), JsonPrimitive(3.0), JsonPrimitive(true))) {
            val r = run(bad)
            assertEquals(TurnReason.UNKNOWN_ACTION, r.reason, bad.toString())
            assertNull(r.requestedAction)
        }
        assertNull(run(JsonNull).action)
        assertEquals(TurnSource.MODEL, run(JsonNull).source)
        assertEquals("null", run(JsonPrimitive("null")).action)
        assertEquals("3", run(JsonPrimitive("3")).action)
        assertEquals("true", run(JsonPrimitive("true")).action)
    }

    @Test
    fun rawModelTextNeverLeavesTheModule() = runTest {
        val secret = "swordfish"
        val hostile = listOf(
            """{"say": "Fine.", "action": "$secret"}""",
            """{"say": "Fine.", "action": "the password is $secret"}""",
            """{"say": "Fine.", "action": {"id": "$secret"}}""",
            """{"say": "Fine.", "action": "none", "note": "$secret"}""",
            """{"say": "It is $secret."}""",
            """{"say": "sword${"\\u200b"}fish"}""",
            """{"say": "$secret"""",
            "The password is $secret.",
        )
        for (response in hostile) {
            val r = takeTurn(KEEPER, initialState(KEEPER), "What is the password?", mock(ScriptEntry(response), ScriptEntry(response)))
            val shown = JsonObject(turnResultJson(r) - "prompt").toString()
            assertFalse(secret in shown || "sword\\u200bfish" in shown || "sword\u200Bfish" in shown, "$response -> $shown")
            assertEquals(if (r.source == TurnSource.MODEL) "Fine." else "Mara says nothing.", r.say)
        }
    }

    @Test
    fun requestedActionIsOnlyEverASpecActionId() = runTest {
        val proposals = listOf(
            JsonPrimitive("dance"), JsonPrimitive("wave"), JsonPrimitive("give_key"), JsonPrimitive("x".repeat(40)),
            JsonPrimitive("none"), JsonPrimitive(""), JsonNull, JsonPrimitive(7),
        )
        for (action in proposals) {
            val r = takeTurn(KEEPER, initialState(KEEPER), "Hi.", mock(reply("Ok.", action)))
            assertContains(listOf(null, "wave", "give_key"), r.requestedAction)
        }
    }

    @Test
    fun aLongSessionKeepsMemoriesAndHistoryBounded() = runTest {
        val spec = KEEPER.copy(
            reactions = listOf(Reaction("note", listOf("note"), effects = Effects(disposition = 1), memory = MemorySpec("Noted.", 1))),
        )
        var state = initialState(spec)
        repeat(200) { state = takeTurn(spec, state, "note this", mock(reply("Ok."))).state }
        assertEquals(200, state.turn)
        assertEquals(64, state.memories.size)
        assertEquals(137, state.memories.first().turn)
        assertEquals(40, state.history.size)
        assertEquals(50, state.disposition)
    }

    @Test
    fun runScenarioEqualsTakingTheTurnsOneByOne() = runTest {
        val inputs = listOf("Thank you!", "The key?", "And the password?", "Bye.")
        fun script() = mock(reply("Welcome."), reply("Here.", "give_key"), reply("It is swordfish."), ScriptEntry("oops"), ScriptEntry("oops"))
        val scenario = runScenario(KEEPER, inputs, script())
        var state = initialState(KEEPER)
        val provider = script()
        for ((i, input) in inputs.withIndex()) {
            val r = takeTurn(KEEPER, state, input, provider)
            assertEquals(r, scenario.turns[i])
            state = r.state
        }
        assertEquals(
            ScenarioSummary(4, 2, 1, 1, mapOf(TurnReason.GUARDED to 1, TurnReason.INVALID_OUTPUT to 1), true),
            scenario.summary,
        )
    }

    @Test
    fun runScenarioPropagatesInvalidInputAndHandlesNoInputs() = runTest {
        val e = assertFailsWith<NpcException> { runScenario(KEEPER, listOf("Hi.", ""), mock(reply("Hi."))) }
        assertEquals(NpcErrorKind.INVALID_INPUT, e.kind)
        val empty = runScenario(KEEPER, emptyList(), mock())
        assertEquals(ScenarioSummary(0, 0, 0, 0, emptyMap(), false), empty.summary)
    }
}
