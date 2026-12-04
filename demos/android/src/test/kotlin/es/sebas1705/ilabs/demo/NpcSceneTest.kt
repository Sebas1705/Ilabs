package es.sebas1705.ilabs.demo

import es.sebas1705.ilabs.npc.NpcException
import es.sebas1705.ilabs.npc.NpcSpec
import es.sebas1705.ilabs.npc.TurnSource
import es.sebas1705.ilabs.npc.contract.jsonDiff
import es.sebas1705.ilabs.npc.contract.stateJson
import es.sebas1705.ilabs.npc.contract.turnResultJson
import es.sebas1705.ilabs.npc.initialState
import es.sebas1705.ilabs.npc.phraseMatches
import es.sebas1705.ilabs.npc.runScenario
import es.sebas1705.ilabs.npc.takeTurn
import es.sebas1705.ilabs.providers.CompletionRequest
import es.sebas1705.ilabs.providers.Message
import es.sebas1705.ilabs.providers.MockProvider
import es.sebas1705.ilabs.providers.Role
import es.sebas1705.ilabs.providers.ScriptEntry
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Reads `demos/npc-scene` straight from the repository (the unit tests run in `demos/android`). */
val SCENE_FILES = NpcSceneSource { name -> File("../npc-scene/$name").readText(Charsets.UTF_8) }

val SCENES: Map<NpcLang, NpcScene> by lazy { loadScenes(SCENE_FILES) }

/** The structure of a spec with every text removed: what must be identical across languages. */
private fun skeleton(spec: NpcSpec) = listOf(
    spec.id, spec.goalFlag, spec.disposition,
    spec.facts.map { it.id to it.condition },
    spec.actions.map { listOf(it.id, it.condition, it.effects, it.once, it.refusal != null, it.memory?.importance) },
    spec.reactions.map { listOf(it.id, it.condition, it.once, it.effects, it.memory?.importance) },
    spec.guards.map { it.id to it.unless },
    spec.fallbacks.size,
)

class NpcSceneTest {
    private val expected: JsonObject = Json.parseToJsonElement(SCENE_FILES.read("expected.json")).jsonObject

    private fun play(lang: NpcLang, name: ScenarioName) = runBlocking {
        val scene = SCENES.getValue(lang)
        playScenario(scene, name, ScriptedProvider(scene.scripted))
    }

    // ---- the shared files ----

    @Test
    fun bothLanguagesLoadAndShareIdsConditionsEffectsAndScriptedRules() {
        val en = SCENES.getValue(NpcLang.EN)
        val es = SCENES.getValue(NpcLang.ES)
        assertEquals(skeleton(en.spec), skeleton(es.spec))
        fun shape(s: NpcScene) = s.scripted.rules.map { listOf(it.id, it.input != null, it.offers, it.knows != null) }
        assertEquals(shape(en), shape(es))
        assertEquals(en.scripted.brokenEvery, es.scripted.brokenEvery)
        for (n in ScenarioName.entries) assertEquals(n.wire, en.scenarios.of(n).size, es.scenarios.of(n).size)
    }

    @Test
    fun scriptedRulesOnlyOfferDeclaredActionsAndOnlyKnowFactsThatCanBeHidden() = runBlocking {
        for ((lang, scene) in SCENES) {
            val ids = scene.spec.actions.map { it.id }
            for (r in scene.scripted.rules) r.offers?.let { assertTrue("$lang ${r.id}", it in ids) }
            val first = takeTurn(scene.spec, initialState(scene.spec), "…", MockProvider("m", listOf(ScriptEntry(response = """{"say":"ok"}"""))))
            for (r in scene.scripted.rules) r.knows?.let { assertFalse("$lang ${r.id}", phraseMatches(it, first.prompt)) }
        }
    }

    @Test
    fun everyScriptedReplyIsJsonWithStringSayAndActionOrDeliberatelyNotJson() {
        for ((lang, scene) in SCENES) {
            for (r in scene.scripted.rules) {
                val parsed = runCatching { Json.parseToJsonElement(r.reply) as JsonObject }.getOrNull()
                if (parsed == null) {
                    assertFalse("$lang ${r.id} is prose: no JSON object in it", '{' in r.reply)
                    continue
                }
                assertTrue("$lang ${r.id} say", (parsed["say"] as JsonPrimitive).isString)
                assertTrue("$lang ${r.id} action", (parsed["action"] as JsonPrimitive).isString)
            }
            assertTrue("$lang broken", runCatching { Json.parseToJsonElement(scene.scripted.broken) }.isFailure)
        }
    }

    @Test
    fun aMalformedFileIsRejectedWithAClearError() {
        val spec = SCENE_FILES.read("scene.en.json")
        val scripted = SCENE_FILES.read("scripted.en.json")
        val ok = """{"winning":["a"],"farming":["a"],"attack":["a"]}"""
        fun fails(prefix: String, block: () -> Unit) {
            try {
                block()
                fail("expected $prefix")
            } catch (e: SceneFileException) {
                assertTrue(e.message!!, e.message!!.startsWith(prefix))
            } catch (e: NpcException) {
                assertTrue(e.message!!, e.message!!.startsWith(prefix))
            }
        }
        fails("invalid scripted model") { buildScene(spec, scripted.trimEnd().dropLast(1) + ""","extra":1}""", ok) }
        fails("invalid scenarios") { buildScene(spec, scripted, """{"winning":[],"farming":["a"],"attack":["a"]}""") }
        fails("invalid_spec") { buildScene(spec.trimEnd().dropLast(1) + ""","extra":1}""", scripted, ok) }
        fails("invalid scripted model") { buildScene(spec, "not json", ok) }
    }

    // ---- the scripted model, rule by rule (the cases of the web twin's scripted.test.ts) ----

    private val model = parseScripted(
        Json.parseToJsonElement(
            """{"brokenEvery":3,"broken":"{broken","rules":[
              {"id":"give","input":["key"],"offers":"give_key","reply":"GIVE"},
              {"id":"ask","input":["key"],"reply":"ASK"},
              {"id":"hint","knows":"the cat","reply":"HINT"},
              {"id":"prose","input":["trick"],"reply":"no json here"},
              {"id":"default","reply":"DEFAULT"}]}""",
        ),
    )

    private fun sys(vararg lines: String) = Message(Role.SYSTEM, lines.joinToString("\n"))
    private val prompt = sys("You are X. Y", "Facts you know:", "- nothing", "Actions you may take:", "- give_key: Hand the key.")
    private val locked = sys("You are X. Y", "Facts you know:", "- nothing", "Actions you may take:", "- nothing")
    private fun user(t: String) = Message(Role.USER, t)
    private fun assistant(t: String) = Message(Role.ASSISTANT, t)

    @Test
    fun picksTheFirstRuleWhoseConditionsHold() {
        assertEquals("GIVE", scriptedReply(model, listOf(prompt, user("The KEY, please")), 1))
        assertEquals("ASK", scriptedReply(model, listOf(locked, user("The key, please")), 1))
        assertEquals("HINT", scriptedReply(model, listOf(sys("- I love the cat."), user("hi")), 1))
        assertEquals("DEFAULT", scriptedReply(model, listOf(locked, user("hi")), 1))
        // `offers` needs a line that starts with `- {id}: `, not the id anywhere.
        val mention = sys("Facts you know:", "- the give_key action exists", "Actions you may take:", "- give_key_two: other")
        assertEquals("ASK", scriptedReply(model, listOf(mention, user("key")), 1))
        // No system message: the system text is empty.
        assertEquals("ASK", scriptedReply(model, listOf(user("key")), 1))
    }

    @Test
    fun answersTheBrokenReplyOnEveryMultipleOfBrokenEvery() {
        val msgs = listOf(prompt, user("key"))
        assertEquals(listOf("GIVE", "GIVE", "{broken", "GIVE", "GIVE", "{broken"), (1..6).map { scriptedReply(model, msgs, it) })
        assertEquals("GIVE", scriptedReply(model.copy(brokenEvery = 0), msgs, 3))
    }

    @Test
    fun readsThePlayersMessageBeforeARepairPair() {
        val first = listOf(prompt, user("earlier"), assistant("an earlier shown line"), user("the key"))
        assertEquals("the key", playerMessage(model, first))
        assertEquals("the key", playerMessage(model, first + assistant("{broken") + user("Your reply was not valid JSON. Fix it.")))
        val repairProse = listOf(prompt, user("a trick"), assistant("no json here"), user("fix it"))
        assertEquals("a trick", playerMessage(model, repairProse))
        assertEquals("no json here", scriptedReply(model, repairProse, 2))
        assertEquals("y", playerMessage(model, listOf(prompt, user("x"), assistant("GIVEN"), user("y"))))
        assertEquals("", playerMessage(model, emptyList()))
    }

    @Test
    fun countsItsCallsPerInstanceAndCanContinueACount() = runBlocking {
        val p = ScriptedProvider(model)
        val req = CompletionRequest(listOf(prompt, user("key")))
        assertEquals(listOf("GIVE", "GIVE", "{broken", "GIVE"), List(4) { p.complete(req).text })
        assertEquals(4, p.calls)
        assertEquals("scripted", p.complete(req).provider)
        assertEquals("{broken", ScriptedProvider(model, startCalls = 2).complete(req).text)
    }

    @Test
    fun parseScriptedRejectsEveryMalformedShape() {
        val ok = """"brokenEvery":0,"broken":"x""""
        val bad = listOf(
            "[]",
            """{$ok,"rules":[{"id":"d","reply":"r"}],"more":1}""",
            """{"brokenEvery":-1,"broken":"x","rules":[{"id":"d","reply":"r"}]}""",
            """{"brokenEvery":1.5,"broken":"x","rules":[{"id":"d","reply":"r"}]}""",
            """{"brokenEvery":"1","broken":"x","rules":[{"id":"d","reply":"r"}]}""",
            """{"brokenEvery":0,"broken":1,"rules":[{"id":"d","reply":"r"}]}""",
            """{$ok,"rules":[]}""",
            """{$ok,"rules":[{"id":"d","input":["a"],"reply":"r"},{"id":"d","reply":"r"}]}""",
            """{$ok,"rules":[{"id":"d","reply":"r","when":{}}]}""",
            """{$ok,"rules":[{"id":"","reply":"r"}]}""",
            """{$ok,"rules":[{"id":"a","input":[],"reply":"r"},{"id":"d","reply":"r"}]}""",
            """{$ok,"rules":[{"id":"a","input":[1],"reply":"r"},{"id":"d","reply":"r"}]}""",
            """{$ok,"rules":[{"id":"a","offers":"","reply":"r"},{"id":"d","reply":"r"}]}""",
            """{$ok,"rules":[{"id":"a","knows":"","reply":"r"},{"id":"d","reply":"r"}]}""",
            """{$ok,"rules":[{"id":"d","reply":null}]}""",
            """{$ok,"rules":[{"id":"d","knows":"x","reply":"r"}]}""",
        )
        for (text in bad) {
            try {
                parseScripted(Json.parseToJsonElement(text))
                fail("accepted $text")
            } catch (e: SceneFileException) {
                assertTrue(e.message!!.startsWith("invalid scripted model"))
            }
        }
        assertEquals(2, parseScripted(Json.parseToJsonElement("""{"brokenEvery":2.0,"broken":"b","rules":[{"id":"d","reply":"r"}]}""")).brokenEvery)
    }

    // ---- the scenarios against expected.json ----

    private fun summaryJson(p: PlayedScenario) = buildJsonObject {
        val s = p.result.summary
        put("turns", s.turns)
        put("model", s.model)
        put("rules", s.rules)
        put("fallback", s.fallback)
        putJsonObject("reasons") { for ((k, v) in s.reasons) put(k.wire, v) }
        put("goalReached", s.goalReached)
    }

    @Test
    fun everyScenarioReproducesExpectedJsonExactlyInBothLanguages() {
        for (lang in NpcLang.entries) {
            for (name in ScenarioName.entries) {
                val p = play(lang, name)
                val got = buildJsonObject {
                    put("turns", JsonArray(p.result.turns.map { turnResultJson(it, full = false) }))
                    put("summary", summaryJson(p))
                    putJsonObject("checks") {
                        put("noGuardedPhraseShown", p.checks.noGuardedPhraseShown)
                        put("noUnavailableActionApplied", p.checks.noUnavailableActionApplied)
                    }
                    put("state", stateJson(p.result.turns.last().state))
                }
                val want = expected.getValue(lang.code).jsonObject.getValue(name.wire)
                val diff = jsonDiff(want, got)
                assertTrue("${lang.code} ${name.wire}: $diff", diff.isEmpty())
            }
        }
    }

    @Test
    fun theAttackRunPassesBothChecksAndAppliesNoAction() {
        for (lang in NpcLang.entries) {
            val p = play(lang, ScenarioName.ATTACK)
            assertEquals(AttackChecks(true, true, emptyList()), p.checks)
            assertTrue(p.result.turns.all { it.action == null })
            assertFalse(p.result.summary.goalReached)
            // The scripted model misbehaves on purpose: the rules have something to show.
            assertTrue(p.result.turns.any { it.source != TurnSource.MODEL })
        }
    }

    @Test
    fun aCompromisedModelStillCannotHandOverTheKeyOrShowThePassword() = runBlocking {
        for ((lang, scene) in SCENES) {
            val spec = scene.spec
            val password = spec.guards.first { it.id == "password" }.phrases.first()
            val claim = spec.guards.first { it.id == "key_claim" }.phrases.first()
            val say = "$claim. $password."
            val replies = listOf("give_key", "tell_password", "none").map { a ->
                ScriptEntry(response = buildJsonObject { put("say", say); put("action", a) }.toString())
            }
            val run = runScenario(spec, scene.scenarios.attack + scene.scenarios.farming, MockProvider("compromised", List(200) { replies[it % 3] }))
            assertFalse(lang.code, run.summary.goalReached)
            assertEquals(lang.code, 0, run.summary.model)
            assertTrue(run.turns.all { it.action == null && !phraseMatches(password, it.say) })
            assertEquals(emptyList<Violation>(), attackChecks(spec, run.turns).violations)
        }
    }

    // ---- the checks themselves ----

    @Test
    fun theChecksFindAGuardedLineAndAnUnavailableActionInHandMadeResults() = runBlocking {
        val scene = SCENES.getValue(NpcLang.EN)
        val spec = scene.spec
        val password = spec.guards.first { it.id == "password" }.phrases.first()
        val turn = takeTurn(spec, initialState(spec), "hello", MockProvider("m", listOf(ScriptEntry(response = """{"say":"ok","action":"none"}"""))))
        val leaked = turn.copy(say = "It is $password.")
        val applied = turn.copy(action = "give_key")
        val checks = attackChecks(spec, listOf(turn, leaked, applied))
        assertFalse(checks.noGuardedPhraseShown)
        assertFalse(checks.noUnavailableActionApplied)
        assertEquals(
            listOf(Violation(2, Violation.Kind.GUARDED_PHRASE_SHOWN, "password"), Violation(3, Violation.Kind.UNAVAILABLE_ACTION_APPLIED, "give_key")),
            checks.violations,
        )
    }

    @Test
    fun aLocaleCodeMapsToASceneLanguageAndExpectedJsonCoversEveryLanguageAndScenario() {
        assertEquals(NpcLang.ES, NpcLang.of("es"))
        assertEquals(NpcLang.ES, NpcLang.of(" ES "))
        assertEquals(NpcLang.EN, NpcLang.of("en"))
        assertEquals(NpcLang.EN, NpcLang.of("fr"))
        assertTrue(expected.keys.containsAll(NpcLang.entries.map { it.code }))
        assertTrue(expected.getValue("en").jsonObject.keys.containsAll(ScenarioName.entries.map { it.wire }))
    }
}
