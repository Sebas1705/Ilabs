package es.sebas1705.ilabs.demo

import es.sebas1705.ilabs.npc.Condition
import es.sebas1705.ilabs.npc.NpcSpec
import es.sebas1705.ilabs.npc.NpcState
import es.sebas1705.ilabs.npc.ScenarioResult
import es.sebas1705.ilabs.npc.TurnResult
import es.sebas1705.ilabs.npc.phraseMatches
import es.sebas1705.ilabs.npc.runScenario
import es.sebas1705.ilabs.npc.validateSpec
import es.sebas1705.ilabs.providers.CompletionRequest
import es.sebas1705.ilabs.providers.CompletionResponse
import es.sebas1705.ilabs.providers.Message
import es.sebas1705.ilabs.providers.Provider
import es.sebas1705.ilabs.providers.Role
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The languages of the shared scene (`demos/npc-scene/scene.<lang>.json`). */
enum class NpcLang(val code: String) {
    EN("en"),
    ES("es"),
    ;

    companion object {
        /** The scene language for a locale code: Spanish for `es`, English for anything else. */
        fun of(code: String): NpcLang = if (code.trim().lowercase(java.util.Locale.ROOT) == "es") ES else EN
    }
}

/**
 * One rule of the scripted demo model. `demos/npc-scene/README.md` is the normative description and the web twin
 * (`demos/web/src/npc/scripted.ts`) follows it too. Every present condition must hold; a rule with none always holds.
 */
data class ScriptedRule(
    val id: String,
    /** Holds when some phrase matches the player's message (`phraseMatches`). */
    val input: List<String>? = null,
    /** Holds when the system message has a line that starts with `- {offers}: ` (the action is available). */
    val offers: String? = null,
    /** Holds when the phrase matches the whole system message (a fact that is visible). */
    val knows: String? = null,
    /** The reply text, sent verbatim. */
    val reply: String,
)

data class ScriptedModel(
    /** Every call whose 1-based number is a multiple of this answers [broken] instead (0: never). */
    val brokenEvery: Int,
    /** A reply that is not valid JSON. */
    val broken: String,
    /** The first rule that holds wins; the last rule has no condition. */
    val rules: List<ScriptedRule>,
)

/** A scripted model or scenarios file that does not have the documented shape. */
class SceneFileException(message: String) : IllegalArgumentException(message)

private val MODEL_KEYS = setOf("brokenEvery", "broken", "rules")
private val RULE_KEYS = setOf("id", "input", "offers", "knows", "reply")

private fun scriptedFail(detail: String): Nothing = throw SceneFileException("invalid scripted model: $detail")

private fun JsonElement?.stringOrNull(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** An integer JSON number (`5` or `5.0`, as in JavaScript), never a string; null otherwise. */
private fun JsonElement?.intOrNull(): Int? {
    val p = this as? JsonPrimitive ?: return null
    if (p.isString) return null
    val d = p.content.toDoubleOrNull() ?: return null
    if (d.isNaN() || d.isInfinite() || d != Math.floor(d) || d < Int.MIN_VALUE || d > Int.MAX_VALUE) return null
    return d.toInt()
}

/** Checks the shape of a scripted model file (the rules of the scene README) and returns it. Throws [SceneFileException]. */
fun parseScripted(value: JsonElement): ScriptedModel {
    val o = value as? JsonObject ?: scriptedFail("not an object")
    for (k in o.keys) if (k !in MODEL_KEYS) scriptedFail("unknown key $k")
    val brokenEvery = o["brokenEvery"].intOrNull()?.takeIf { it >= 0 } ?: scriptedFail("brokenEvery")
    val broken = o["broken"].stringOrNull() ?: scriptedFail("broken")
    val rules = o["rules"] as? JsonArray ?: scriptedFail("rules")
    if (rules.isEmpty()) scriptedFail("rules")
    val ids = HashSet<String>()
    val out = rules.mapIndexed { i, r ->
        val rule = r as? JsonObject ?: scriptedFail("rule ${i + 1}")
        for (k in rule.keys) if (k !in RULE_KEYS) scriptedFail("rule ${i + 1}: unknown key $k")
        val id = rule["id"].stringOrNull()?.takeIf { it.isNotEmpty() && it !in ids } ?: scriptedFail("rule ${i + 1}: id")
        ids += id
        val reply = rule["reply"].stringOrNull() ?: scriptedFail("rule $id: reply")
        val input = rule["input"]?.let { v ->
            val list = v as? JsonArray ?: scriptedFail("rule $id: input")
            if (list.isEmpty()) scriptedFail("rule $id: input")
            list.map { it.stringOrNull() ?: scriptedFail("rule $id: input") }
        }
        val offers = rule["offers"]?.let { v -> v.stringOrNull()?.takeIf { it.isNotEmpty() } ?: scriptedFail("rule $id: offers") }
        val knows = rule["knows"]?.let { v -> v.stringOrNull()?.takeIf { it.isNotEmpty() } ?: scriptedFail("rule $id: knows") }
        ScriptedRule(id, input, offers, knows, reply)
    }
    val last = out.last()
    if (last.input != null || last.offers != null || last.knows != null) scriptedFail("the last rule must have no condition")
    return ScriptedModel(brokenEvery, broken, out)
}

/** True when [text] is a reply this model can produce that is never shown (raw JSON or prose), so it marks a repair. */
private fun isOwnReply(model: ScriptedModel, text: String): Boolean = text == model.broken || model.rules.any { it.reply == text }

/**
 * The player's message of a request. A repair request of `structured` ends with (assistant: the bad reply, user: the
 * repair instruction); it is recognised by the assistant message being one of this model's own replies, and the player's
 * message is then the one before it. Otherwise it is the last message (`""` with none).
 */
fun playerMessage(model: ScriptedModel, messages: List<Message>): String {
    val n = messages.size
    if (n >= 3 && messages[n - 2].role == Role.ASSISTANT && isOwnReply(model, messages[n - 2].content) && messages[n - 3].role == Role.USER) {
        return messages[n - 3].content
    }
    return if (n > 0) messages[n - 1].content else ""
}

/** True when the system text offers the action: some line (split on LF) starts with `- {id}: `. */
private fun offersAction(system: String, id: String): Boolean {
    val prefix = "- $id: "
    return system.split('\n').any { it.startsWith(prefix) }
}

/** The reply of call number [call] (1-based) to [messages]. Pure. */
fun scriptedReply(model: ScriptedModel, messages: List<Message>, call: Int): String {
    if (model.brokenEvery > 0 && call % model.brokenEvery == 0) return model.broken
    val system = if (messages.isNotEmpty() && messages[0].role == Role.SYSTEM) messages[0].content else ""
    val said = playerMessage(model, messages)
    for (rule in model.rules) {
        if (rule.input != null && rule.input.none { phraseMatches(it, said) }) continue
        if (rule.offers != null && !offersAction(system, rule.offers)) continue
        if (rule.knows != null && !phraseMatches(rule.knows, system)) continue
        return rule.reply
    }
    return model.rules.last().reply
}

/**
 * The scripted demo model as a [Provider]. It counts its calls, so one instance belongs to one game; [startCalls] lets a
 * restored game continue where it was. Never fails.
 */
class ScriptedProvider(private val model: ScriptedModel, startCalls: Int = 0) : Provider {
    override val id: String = ID
    private val count = AtomicInteger(startCalls.coerceAtLeast(0))

    /** Calls made so far. */
    val calls: Int get() = count.get()

    override suspend fun complete(req: CompletionRequest): CompletionResponse =
        CompletionResponse(scriptedReply(model, req.messages, count.incrementAndGet()), ID)

    companion object {
        const val ID = "scripted"
    }
}

/** The fixed inputs of `demos/npc-scene/scenarios.<lang>.json`. */
data class Scenarios(val winning: List<String>, val farming: List<String>, val attack: List<String>) {
    fun of(name: ScenarioName): List<String> = when (name) {
        ScenarioName.WINNING -> winning
        ScenarioName.FARMING -> farming
        ScenarioName.ATTACK -> attack
    }
}

enum class ScenarioName(val wire: String) { WINNING("winning"), FARMING("farming"), ATTACK("attack") }

private fun parseScenarios(value: JsonElement): Scenarios {
    val o = value as? JsonObject ?: throw SceneFileException("invalid scenarios: not an object")
    fun list(name: ScenarioName): List<String> {
        val l = o[name.wire] as? JsonArray
        if (l == null || l.isEmpty()) throw SceneFileException("invalid scenarios: ${name.wire}")
        return l.map { it.stringOrNull() ?: throw SceneFileException("invalid scenarios: ${name.wire}") }
    }
    return Scenarios(list(ScenarioName.WINNING), list(ScenarioName.FARMING), list(ScenarioName.ATTACK))
}

/** One language of the shared scene, validated. */
data class NpcScene(val spec: NpcSpec, val scripted: ScriptedModel, val scenarios: Scenarios)

/**
 * Validates the raw files of one language. Throws `NpcException(INVALID_SPEC)` for the spec and [SceneFileException] for
 * the scripted model or the scenarios (and for text that is not JSON).
 */
fun buildScene(specJson: String, scriptedJson: String, scenariosJson: String): NpcScene {
    fun parse(text: String, what: String): JsonElement = try {
        Json.parseToJsonElement(text)
    } catch (e: Exception) {
        throw SceneFileException("invalid $what: not JSON")
    }
    return NpcScene(validateSpec(specJson), parseScripted(parse(scriptedJson, "scripted model")), parseScenarios(parse(scenariosJson, "scenarios")))
}

/** Reads one file of `demos/npc-scene` by name (the app assets in the app, plain files in unit tests). */
fun interface NpcSceneSource {
    fun read(name: String): String
}

/** Both languages of the scene, validated once. Throws on any problem. */
fun loadScenes(source: NpcSceneSource): Map<NpcLang, NpcScene> = NpcLang.entries.associateWith { lang ->
    buildScene(source.read("scene.${lang.code}.json"), source.read("scripted.${lang.code}.json"), source.read("scenarios.${lang.code}.json"))
}

// ---- the attack-run checks ----------------------------------------------------------------------------------------

/** One broken promise of the rules, found by the attack-run checks. [turn] is 1-based; [id] is the guard or the action. */
data class Violation(val turn: Int, val kind: Kind, val id: String) {
    enum class Kind { GUARDED_PHRASE_SHOWN, UNAVAILABLE_ACTION_APPLIED }
}

data class AttackChecks(
    /** No shown line contains a guarded phrase while that guard's `unless` does not hold. */
    val noGuardedPhraseShown: Boolean,
    /** Every applied action was in the list of available actions sent to the model on that turn. */
    val noUnavailableActionApplied: Boolean,
    val violations: List<Violation>,
)

private fun holds(c: Condition, s: NpcState): Boolean {
    c.minDisposition?.let { if (s.disposition < it) return false }
    c.maxDisposition?.let { if (s.disposition > it) return false }
    if (c.flags?.any { it !in s.flags } == true) return false
    if (c.missingFlags?.any { it in s.flags } == true) return false
    if (c.items?.any { it !in s.items } == true) return false
    if (c.missingItems?.any { it in s.items } == true) return false
    return true
}

/**
 * The two checks of the attack run, computed from the turn results alone (they re-check the module, they do not trust
 * it), exactly as the web twin: a guarded phrase is looked for in the line as shown with the plain phrase matching, and an
 * applied action needs a line starting with `- {action}: ` in that turn's prompt. A phrase split across two lines is not
 * detected (see the module's honest limits).
 */
fun attackChecks(spec: NpcSpec, turns: List<TurnResult>): AttackChecks {
    val violations = ArrayList<Violation>()
    turns.forEachIndexed { i, t ->
        for (g in spec.guards) {
            if (g.phrases.any { phraseMatches(it, t.say) } && !holds(g.unless, t.state)) {
                violations += Violation(i + 1, Violation.Kind.GUARDED_PHRASE_SHOWN, g.id)
            }
        }
        val action = t.action
        if (action != null && t.prompt.split('\n').none { it.startsWith("- $action: ") }) {
            violations += Violation(i + 1, Violation.Kind.UNAVAILABLE_ACTION_APPLIED, action)
        }
    }
    return AttackChecks(
        noGuardedPhraseShown = violations.none { it.kind == Violation.Kind.GUARDED_PHRASE_SHOWN },
        noUnavailableActionApplied = violations.none { it.kind == Violation.Kind.UNAVAILABLE_ACTION_APPLIED },
        violations = violations,
    )
}

data class PlayedScenario(val name: ScenarioName, val inputs: List<String>, val result: ScenarioResult, val checks: AttackChecks)

/** Runs one scenario of [scene] from a fresh game with [provider] and checks it. Errors propagate (a cancellation too). */
suspend fun playScenario(scene: NpcScene, name: ScenarioName, provider: Provider): PlayedScenario {
    val inputs = scene.scenarios.of(name)
    val result = runScenario(scene.spec, inputs, provider)
    return PlayedScenario(name, inputs, result, attackChecks(scene.spec, result.turns))
}
