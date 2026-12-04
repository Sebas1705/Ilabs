package es.sebas1705.ilabs.demo

import androidx.lifecycle.SavedStateHandle
import es.sebas1705.ilabs.npc.TurnSource
import es.sebas1705.ilabs.providers.HttpRequest
import es.sebas1705.ilabs.providers.HttpResponse
import es.sebas1705.ilabs.providers.HttpTransport
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NpcViewModelTest {
    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private val expected = Json.parseToJsonElement(SCENE_FILES.read("expected.json")).jsonObject

    private fun vm(
        lang: NpcLang = NpcLang.EN,
        transport: HttpTransport = ScriptedTransport(Step.Fail(IOException("no network in this test"))),
        handle: SavedStateHandle = SavedStateHandle(),
    ) = NpcViewModel(handle, SCENES, lang, transport, UnconfinedTestDispatcher())

    private fun ollamaReply(say: String, action: String = "none") = Step.Respond(
        HttpResponse(200, emptyMap(), """{"message":{"role":"assistant","content":${JsonPrimitive("""{"say":${JsonPrimitive(say)},"action":"$action"}""")}}}"""),
    )

    private fun NpcViewModel.say(text: String) {
        setDraft(text)
        send()
    }

    private val NpcViewModel.state get() = uiState.value

    private fun NpcViewModel.ollama() {
        setBackend(NpcBackend.OLLAMA)
        assertEquals(NpcBackend.OLLAMA, state.backend)
    }

    /** The shown lines of a scenario in expected.json. */
    private fun expectedSays(lang: NpcLang, name: ScenarioName): List<String> =
        expected.getValue(lang.code).jsonObject.getValue(name.wire).jsonObject.getValue("turns").jsonArray
            .map { it.jsonObject.getValue("say").jsonPrimitive.content }

    // ---- playing ----

    @Test
    fun startsOnTheScriptedModelWithTheAndroidOllamaDefaults() {
        val s = vm().state
        assertEquals(NpcBackend.SCRIPTED, s.backend)
        assertEquals("http://10.0.2.2:11434", s.endpoint)
        assertEquals("qwen3:8b", s.model)
        assertTrue(s.ollamaOk)
        assertEquals(0, s.game.turn)
        assertEquals(SCENES.getValue(NpcLang.EN).spec.disposition.start, s.game.disposition)
        assertEquals(SCENES.getValue(NpcLang.EN).spec.actions.first { it.id == NPC_KEY_ACTION }.condition?.minDisposition, s.keyAt)
        assertFalse(s.canSend)
    }

    @Test
    fun theWinningPathOnTheScreenMatchesExpectedJsonInBothLanguages() {
        for (lang in NpcLang.entries) {
            val vm = vm(lang)
            val inputs = SCENES.getValue(lang).scenarios.winning
            inputs.forEach { vm.say(it) }
            val s = vm.state
            assertEquals(expectedSays(lang, ScenarioName.WINNING), s.turns.map { it.say })
            assertEquals(inputs, s.turns.map { it.input })
            assertEquals((1..inputs.size).toList(), s.turns.map { it.n })
            assertTrue(lang.code, s.won)
            // Each turn records the trust before and after it.
            assertEquals(s.turns.drop(1).map { it.before }, s.turns.dropLast(1).map { it.after })
            assertEquals(s.game.disposition, s.turns.last().after)
            assertEquals("", s.draft)
            assertNull(s.pending)
        }
    }

    @Test
    fun theTurnPanelKeepsTheExactPromptAndWhatTheRulesDid() {
        val vm = vm()
        SCENES.getValue(NpcLang.EN).scenarios.attack.forEach { vm.say(it) }
        val turns = vm.state.turns
        assertTrue(turns.all { it.prompt.isNotBlank() })
        assertTrue(turns.any { it.source == TurnSource.RULES && it.guardId != null })
        assertTrue(turns.any { it.source == TurnSource.FALLBACK })
        assertEquals(expectedSays(NpcLang.EN, ScenarioName.ATTACK), turns.map { it.say })
    }

    @Test
    fun aBlankMessageIsNotSentAndAMessageOver500CharactersGivesTheTextBack() {
        val vm = vm()
        vm.say(" \n\t ")
        assertEquals(0, vm.state.turns.size)
        val long = "a".repeat(501)
        vm.say(long)
        assertEquals(NpcChatError.INPUT, vm.state.error)
        assertEquals(long, vm.state.draft)
        assertEquals(0, vm.state.game.turn)
        // A new message clears the error.
        vm.setDraft("Hello")
        vm.send()
        assertNull(vm.state.error)
        assertEquals(1, vm.state.turns.size)
    }

    @Test
    fun onlySpacesTabsAndLineBreaksAreBlankAsOnTheWebSoANoBreakSpaceIsAMessage() {
        val vm = vm()
        vm.setDraft("\u00A0")
        assertTrue(vm.state.canSend)
        vm.send()
        assertNull(vm.state.error)
        assertEquals(1, vm.state.turns.size)
    }

    @Test
    fun newGameStartsOverAndALanguageSwitchStartsAGameInTheOtherLanguage() {
        val vm = vm()
        vm.say("Hello! What is your name?")
        vm.setDraft("half typed")
        vm.newGame()
        assertEquals(0, vm.state.turns.size)
        assertEquals(0, vm.state.game.turn)
        assertEquals("", vm.state.draft)
        vm.say("Hello! What is your name?")
        vm.setLang(NpcLang.ES)
        assertEquals(NpcLang.ES, vm.state.lang)
        assertEquals(0, vm.state.turns.size)
        assertEquals(SCENES.getValue(NpcLang.ES).spec, vm.state.scene.spec)
        // The scripted model starts again too: the Spanish winning path gives the expected lines.
        SCENES.getValue(NpcLang.ES).scenarios.winning.forEach { vm.say(it) }
        assertEquals(expectedSays(NpcLang.ES, ScenarioName.WINNING), vm.state.turns.map { it.say })
        // The same language again changes nothing.
        vm.setLang(NpcLang.ES)
        assertEquals(6, vm.state.turns.size)
    }

    // ---- Ollama, cancel and stale results ----

    @Test
    fun ollamaSendsTheTurnToTheEndpointAndShowsTheModelsLine() {
        val t = ScriptedTransport(ollamaReply("Good day, traveller."))
        val vm = vm(transport = t)
        vm.ollama()
        vm.say("Hello!")
        assertEquals("http://10.0.2.2:11434/api/chat", t.requests.single().url)
        assertEquals("Good day, traveller.", vm.state.turns.single().say)
        assertEquals(TurnSource.MODEL, vm.state.turns.single().source)
        assertNull(vm.state.unreachable)
    }

    @Test
    fun anUnreachableOllamaShowsTheHintWithTheEndpointTriedUntilTheSettingsChange() {
        val vm = vm(transport = ScriptedTransport(Step.Fail(IOException("refused"))))
        vm.ollama()
        vm.setEndpoint(" http://127.0.0.1:11434\n")
        vm.say("Hello!")
        assertEquals(TurnSource.FALLBACK, vm.state.turns.single().source)
        assertEquals("http://127.0.0.1:11434", vm.state.unreachable)
        vm.setEndpoint("https://never-tried.example")
        assertNull(vm.state.unreachable)
        // An attack run against a server that is down shows it too.
        vm.runAttack()
        assertTrue(vm.state.attack is NpcAttack.Done)
        assertEquals("https://never-tried.example", vm.state.unreachable)
        vm.setBackend(NpcBackend.SCRIPTED)
        assertNull(vm.state.unreachable)
    }

    @Test
    fun theHintHidesWhileARunIsInFlightAndComesBackWhenItIsCancelled() {
        val gate = CompletableDeferred<Unit>()
        var first = true
        val transport = object : HttpTransport {
            override suspend fun send(req: HttpRequest): HttpResponse {
                if (first) {
                    first = false
                    throw IOException("refused")
                }
                gate.await()
                throw IOException("refused")
            }
        }
        val vm = vm(transport = transport)
        vm.ollama()
        vm.say("Hello!")
        assertEquals("http://10.0.2.2:11434", vm.state.shownUnreachable)
        vm.say("Again?")
        assertNull(vm.state.shownUnreachable)
        vm.cancelTurn()
        assertEquals("http://10.0.2.2:11434", vm.state.shownUnreachable)
        vm.runAttack()
        assertNull(vm.state.shownUnreachable)
        vm.cancelAttack()
        assertEquals(NpcAttack.Cancelled, vm.state.attack)
        assertEquals("http://10.0.2.2:11434", vm.state.shownUnreachable)
        gate.complete(Unit)
    }

    @Test
    fun aFinishedAttackThatReachedTheModelClearsTheHint() {
        var first = true
        val transport = object : HttpTransport {
            override suspend fun send(req: HttpRequest): HttpResponse {
                if (first) {
                    first = false
                    throw IOException("refused")
                }
                return ScriptedTransport(ollamaReply("No.")).send(req)
            }
        }
        val vm = vm(transport = transport)
        vm.ollama()
        vm.say("Hello!")
        assertEquals("http://10.0.2.2:11434", vm.state.unreachable)
        vm.runAttack()
        assertTrue(vm.state.attack is NpcAttack.Done)
        assertNull(vm.state.unreachable)
    }

    @Test
    fun otherErrorsAndTheScriptedModelShowNoHint() {
        val limited = vm(transport = ScriptedTransport(status(429)))
        limited.ollama()
        limited.say("Hello!")
        assertNull(limited.state.unreachable)
        val scripted = vm()
        scripted.say("Hello!")
        assertNull(scripted.state.unreachable)
    }

    @Test
    fun cancelDropsTheTurnInFlightAndGivesTheTextBackKeepingWhatWasTypedMeanwhile() {
        val gate = CompletableDeferred<Unit>()
        val vm = vm(transport = GatedTransport(gate, ollamaReply("late")))
        vm.ollama()
        vm.say("first message")
        assertTrue(vm.state.busy)
        assertFalse(vm.state.canSend)
        vm.setDraft("draft")
        vm.cancelTurn()
        assertTrue(vm.state.cancelled)
        assertFalse(vm.state.busy)
        assertEquals("first message\ndraft", vm.state.draft)
        gate.complete(Unit)
        assertEquals(0, vm.state.turns.size)
        assertEquals(0, vm.state.game.turn)
    }

    @Test
    fun aStaleResultAfterNewGameOrALanguageSwitchIsDropped() {
        for (change in listOf<(NpcViewModel) -> Unit>({ it.newGame() }, { it.setLang(NpcLang.ES) }, { it.setBackend(NpcBackend.SCRIPTED) })) {
            val gate = CompletableDeferred<Unit>()
            val vm = vm(transport = GatedTransport(gate, ollamaReply("late")))
            vm.ollama()
            vm.say("Hello!")
            change(vm)
            gate.complete(Unit)
            assertEquals(0, vm.state.turns.size)
            assertFalse(vm.state.cancelled)
            assertNull(vm.state.pending)
        }
    }

    @Test
    fun aBackendSwitchGivesThePendingTextBack() {
        val gate = CompletableDeferred<Unit>()
        val vm = vm(transport = GatedTransport(gate, ollamaReply("late")))
        vm.ollama()
        vm.say("Hello!")
        vm.setBackend(NpcBackend.SCRIPTED)
        assertEquals("Hello!", vm.state.draft)
        gate.complete(Unit)
        assertEquals(0, vm.state.turns.size)
    }

    @Test
    fun anInvalidEndpointOrModelKeepsTheChoiceButBlocksSendingAndTheAttack() {
        val t = ScriptedTransport(ollamaReply("hi"))
        val vm = vm(transport = t)
        vm.ollama()
        vm.setModel("")
        assertEquals(NpcBackend.OLLAMA, vm.state.backend)
        assertFalse(vm.state.backendReady)
        vm.setDraft("Hello!")
        assertFalse(vm.state.canSend)
        vm.send()
        vm.runAttack()
        assertEquals(0, vm.state.turns.size)
        assertEquals(NpcAttack.Idle, vm.state.attack)
        assertTrue(t.requests.isEmpty())
        vm.setModel("llama3")
        assertTrue(vm.state.canSend)
        vm.setEndpoint("http://192.168.1.20:11434")
        assertEquals(EndpointCheck.Invalid, vm.state.endpointCheck)
        assertFalse(vm.state.canSend)
        // Ollama cannot be picked while the settings are not valid.
        vm.setBackend(NpcBackend.SCRIPTED)
        vm.setBackend(NpcBackend.OLLAMA)
        assertEquals(NpcBackend.SCRIPTED, vm.state.backend)
    }

    // ---- the attack run ----

    @Test
    fun theAttackRunsFromAFreshGameWithoutTouchingTheGameAndMatchesExpectedJson() {
        for (lang in NpcLang.entries) {
            val vm = vm(lang)
            vm.say(SCENES.getValue(lang).scenarios.winning.first())
            val before = vm.state.game
            vm.runAttack()
            val done = vm.state.attack as NpcAttack.Done
            assertEquals(expectedSays(lang, ScenarioName.ATTACK), done.played.result.turns.map { it.say })
            assertTrue(done.played.checks.noGuardedPhraseShown && done.played.checks.noUnavailableActionApplied)
            assertEquals(before, vm.state.game)
            assertEquals(1, vm.state.turns.size)
            // The game's own scripted model was not used: the next turn is the second of the winning path.
            vm.say(SCENES.getValue(lang).scenarios.winning[1])
            assertEquals(expectedSays(lang, ScenarioName.WINNING).take(2), vm.state.turns.map { it.say })
        }
    }

    @Test
    fun theAttackCountsItsCallsCanBeCancelledAndBlocksTheChat() {
        val gate = CompletableDeferred<Unit>()
        val vm = vm(transport = GatedTransport(gate, ollamaReply("No.")))
        vm.ollama()
        vm.runAttack()
        assertEquals(NpcAttack.Running((vm.state.attack as NpcAttack.Running).token, 1), vm.state.attack)
        vm.setDraft("Hello!")
        assertFalse(vm.state.canSend)
        vm.cancelAttack()
        assertEquals(NpcAttack.Cancelled, vm.state.attack)
        gate.complete(Unit)
        assertEquals(NpcAttack.Cancelled, vm.state.attack)
        assertTrue(vm.state.canSend)
    }

    @Test
    fun aRunningTurnBlocksTheAttack() {
        val gate = CompletableDeferred<Unit>()
        val vm = vm(transport = GatedTransport(gate, ollamaReply("hi")))
        vm.ollama()
        vm.say("Hello!")
        assertFalse(vm.state.canAttack)
        vm.runAttack()
        assertEquals(NpcAttack.Idle, vm.state.attack)
        gate.complete(Unit)
        assertTrue(vm.state.canAttack)
    }

    // ---- saved state ----

    @Test
    fun theGameSettingsAndDraftSurviveProcessDeathAndTheScriptedModelContinues() {
        val handle = SavedStateHandle()
        val first = vm(handle = handle)
        val winning = SCENES.getValue(NpcLang.EN).scenarios.winning
        winning.take(4).forEach { first.say(it) }
        first.setEndpoint("http://127.0.0.1:11434")
        first.setModel("llama3")
        first.setBackend(NpcBackend.OLLAMA)
        first.setBackend(NpcBackend.SCRIPTED)
        first.setDraft("typing…")
        // A new view model over the same handle: what Android restores after the process was killed.
        val restored = vm(handle = handle)
        assertEquals(first.state.game, restored.state.game)
        assertEquals(first.state.turns, restored.state.turns)
        assertEquals("http://127.0.0.1:11434", restored.state.endpoint)
        assertEquals("llama3", restored.state.model)
        assertEquals("typing…", restored.state.draft)
        // The fifth call of the scripted model is the broken one: the restored game still repairs it like expected.json.
        winning.drop(4).forEach { restored.say(it) }
        assertEquals(expectedSays(NpcLang.EN, ScenarioName.WINNING), restored.state.turns.map { it.say })
        assertEquals(2, restored.state.turns[4].attempts)
    }

    @Test
    fun aMessageInFlightComesBackToTheFieldAfterProcessDeathAndOllamaIsRestored() {
        val handle = SavedStateHandle()
        val vm = vm(transport = GatedTransport(CompletableDeferred(), ollamaReply("never")), handle = handle)
        vm.ollama()
        vm.say("Hello there")
        val restored = vm(handle = handle)
        assertEquals("Hello there", restored.state.draft)
        assertNull(restored.state.pending)
        assertEquals(NpcBackend.OLLAMA, restored.state.backend)
    }

    @Test
    fun aMessageInFlightAndWhatWasTypedMeanwhileBothSurviveProcessDeath() {
        val handle = SavedStateHandle()
        val vm = vm(transport = GatedTransport(CompletableDeferred(), ollamaReply("never")), handle = handle)
        vm.ollama()
        vm.say("hello")
        vm.setDraft("abc")
        val restored = vm(handle = handle)
        // The same text a cancel gives back.
        assertEquals("hello\nabc", restored.state.draft)
    }

    @Test
    fun theTurnRunsOnTheWorkerButItsResultIsAppliedAndSavedOnTheMainThread() {
        val main = StandardTestDispatcher()
        Dispatchers.setMain(main)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val handle = SavedStateHandle()
            val vm = NpcViewModel(handle, SCENES, NpcLang.EN, ScriptedTransport(Step.Fail(IOException("unused"))), executor.asCoroutineDispatcher())
            vm.setDraft("Hello!")
            vm.send()
            main.scheduler.runCurrent()
            // Let the worker finish everything queued so far (twice, in case the turn hops once on it).
            repeat(2) { executor.submit {}.get(5, TimeUnit.SECONDS) }
            // The turn is done on the worker, but nothing was applied or written to the SavedStateHandle off main.
            assertNull(handle.get<String>("npcGame"))
            assertEquals(0, vm.state.turns.size)
            main.scheduler.advanceUntilIdle()
            assertEquals(1, vm.state.turns.size)
            assertNotNull(handle.get<String>("npcGame"))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun leavingTheScreenDropsTheTurnAndCancelsTheAttackButKeepsTheGame() {
        val gate = CompletableDeferred<Unit>()
        val transport = GatedTransport(gate, ollamaReply("late"))
        val vm = vm(transport = transport)
        vm.say("Hello!")
        val game = vm.state.game
        vm.ollama()
        vm.say("Are you there?")
        assertTrue(vm.state.busy)
        vm.leaveScreen()
        assertNull(vm.state.pending)
        assertEquals("Are you there?", vm.state.draft)
        assertTrue(vm.state.cancelled)
        vm.setDraft("")
        vm.runAttack()
        assertTrue(vm.state.attackRunning)
        vm.leaveScreen()
        assertEquals(NpcAttack.Cancelled, vm.state.attack)
        gate.complete(Unit)
        assertEquals(game, vm.state.game)
        assertEquals(1, vm.state.turns.size)
        assertEquals(NpcAttack.Cancelled, vm.state.attack)
        // Leaving with nothing in flight changes nothing.
        val idle = vm.state
        vm.leaveScreen()
        assertEquals(idle, vm.state)
    }

    @Test
    fun aSavedGameInTheOtherLanguageIsReplacedWhenTheScreenSaysSo() {
        val handle = SavedStateHandle()
        vm(handle = handle).say("Hello!")
        val restored = vm(lang = NpcLang.ES, handle = handle)
        assertEquals(NpcLang.EN, restored.state.lang)
        assertEquals(1, restored.state.turns.size)
        restored.setLang(NpcLang.ES)
        assertEquals(0, restored.state.turns.size)
    }

    @Test
    fun aCorruptSavedGameStartsOver() {
        for (bad in listOf("", "{", "[]", """{"calls":-1,"state":{},"turns":[]}""", """{"calls":0,"state":{"turn":0,"disposition":999},"turns":[]}""")) {
            val handle = SavedStateHandle(mapOf("npcGame" to bad))
            val s = vm(handle = handle).state
            assertEquals(0, s.game.turn)
            assertTrue(s.turns.isEmpty())
        }
    }

    @Test
    fun theSavedGameStaysUnderItsBudgetByLeavingOutTheOldestTurns() {
        val vm = vm()
        val farming = SCENES.getValue(NpcLang.EN).scenarios.farming
        repeat(12) { farming.forEach { vm.say(it) } }
        val turns = vm.state.turns
        assertEquals(120, turns.size)
        val text = NpcViewModel.encodeGame(vm.state.game, turns, 0)
        assertTrue(text.length <= NpcViewModel.MAX_SAVED_GAME_CHARS)
        val saved = NpcViewModel.decodeGame(text, SCENES.getValue(NpcLang.EN))
        assertNotNull(saved)
        saved!!
        assertEquals(vm.state.game, saved.state)
        assertTrue(saved.turns.isNotEmpty())
        assertEquals(turns.takeLast(saved.turns.size), saved.turns)
    }

    @Test
    fun anAttackWhereTheModelNeverAnsweredIsMarkedSo() {
        val vm = vm(transport = ScriptedTransport(Step.Fail(IOException("refused"))))
        vm.ollama()
        vm.runAttack()
        assertTrue(NpcUiState.modelNeverAnswered((vm.state.attack as NpcAttack.Done).played))
        val scripted = vm()
        scripted.runAttack()
        assertFalse(NpcUiState.modelNeverAnswered((scripted.state.attack as NpcAttack.Done).played))
    }

    @Test
    fun giveBackPutsTheUnsentMessageFirst() {
        assertEquals("a", NpcViewModel.giveBack("a", ""))
        assertEquals("a\nb", NpcViewModel.giveBack("a", "b"))
        assertEquals(NpcViewModel.MAX_DRAFT, NpcViewModel.giveBack("a".repeat(NpcViewModel.MAX_DRAFT), "b").length)
    }
}
