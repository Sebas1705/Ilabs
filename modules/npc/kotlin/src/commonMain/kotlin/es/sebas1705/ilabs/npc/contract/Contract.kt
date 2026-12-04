package es.sebas1705.ilabs.npc.contract

import es.sebas1705.ilabs.npc.Memory
import es.sebas1705.ilabs.npc.NpcException
import es.sebas1705.ilabs.npc.NpcState
import es.sebas1705.ilabs.npc.TurnOptions
import es.sebas1705.ilabs.npc.TurnResult
import es.sebas1705.ilabs.npc.initialState
import es.sebas1705.ilabs.npc.phraseMatches
import es.sebas1705.ilabs.npc.runScenario
import es.sebas1705.ilabs.npc.takeTurn
import es.sebas1705.ilabs.npc.validateSpec
import es.sebas1705.ilabs.providers.CompletionRequest
import es.sebas1705.ilabs.providers.CompletionResponse
import es.sebas1705.ilabs.providers.ErrorKind
import es.sebas1705.ilabs.providers.Message
import es.sebas1705.ilabs.providers.MockProvider
import es.sebas1705.ilabs.providers.Provider
import es.sebas1705.ilabs.providers.Role
import es.sebas1705.ilabs.providers.ScriptEntry
import es.sebas1705.ilabs.providers.ScriptError
import es.sebas1705.ilabs.structured.parseStrict
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

// The fixture harness of `contracts/npc/README.md` (Fixture format, Comparison and harness, Malformed fixtures).
// Common code: no java.* (usable from the Android demo). Only `NpcException` is caught; nothing else, cancellation
// included.

/** A contract fixture as raw JSON: it is checked against the format rules by [runFixture]. */
class Fixture(val root: JsonElement) {
    val name: String get() = ((root as? JsonObject)?.get("name")).str() ?: ""

    /** `setup.kind`, or "" when absent. */
    val kind: String get() = (((root as? JsonObject)?.get("setup") as? JsonObject)?.get("kind")).str() ?: ""
}

/** What a run produced, in the shape of `expect`, and every request the mock provider received, in order. */
class FixtureRun(val actual: JsonObject, val requests: List<CompletionRequest>)

private fun invalid(reason: String): Nothing = throw IllegalStateException("invalid fixture: $reason")

/** Parses a fixture file with the strict JSON parser; text that is not strict JSON is malformed. */
fun parseFixture(json: String): Fixture = Fixture(parseStrict(json) ?: invalid("not valid strict JSON"))

// ---- raw JSON accessors ---------------------------------------------------------------------------------------------

private fun JsonElement?.str(): String? = (this as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content

private fun JsonElement?.number(): Double? =
    (this as? JsonPrimitive)?.takeIf { it !is JsonNull && !it.isString && it.content != "true" && it.content != "false" }?.doubleOrNull

/** An integral number as a Long (any value a double holds exactly enough for a fixture), or null. */
private fun JsonElement?.integral(): Long? {
    val d = number() ?: return null
    if (d.isNaN() || d.isInfinite() || d != kotlin.math.floor(d)) return null
    if (d < Long.MIN_VALUE.toDouble() || d > Long.MAX_VALUE.toDouble()) return null
    return d.toLong()
}

private fun wrongType(key: String): Nothing = invalid("wrong type: $key")

/** Rejects unknown keys, then missing required keys, of a raw JSON object. */
private fun shape(o: JsonObject, required: List<String>, optional: List<String>) {
    for (k in o.keys) if (k !in required && k !in optional) invalid("unknown key: $k")
    for (k in required) if (k !in o) invalid("missing key: $k")
}

private fun obj(v: JsonElement?, key: String): JsonObject = v as? JsonObject ?: wrongType(key)

private fun arr(v: JsonElement?, key: String): JsonArray = v as? JsonArray ?: wrongType(key)

private fun string(v: JsonElement?, key: String): String = v.str() ?: wrongType(key)

private fun int(v: JsonElement?, key: String): Int {
    val n = v.integral() ?: wrongType(key)
    if (n < Int.MIN_VALUE || n > Int.MAX_VALUE) wrongType(key)
    return n.toInt()
}

private fun strings(v: JsonElement?, key: String): List<String> = arr(v, key).map { string(it, key) }

private class KindSpec(val required: List<String>, val optional: List<String>, val expect: List<String>, val calls: Boolean)

private val KINDS: Map<String, KindSpec> = mapOf(
    "spec" to KindSpec(listOf("spec"), emptyList(), listOf("valid"), false),
    "match" to KindSpec(listOf("phrase", "text"), emptyList(), listOf("matches"), false),
    "turn" to KindSpec(listOf("spec", "input", "provider"), listOf("state", "options"), listOf("result", "request"), true),
    "scenario" to KindSpec(listOf("spec", "inputs", "provider"), listOf("options"), listOf("turns", "summary", "state"), true),
)

private const val PROVIDER_ID = "mock"
private val PROVIDER_ERROR_KINDS: Map<String, ErrorKind> = ErrorKind.entries.associateBy { it.wire }
private val ROLES: Map<String, Role> = mapOf("system" to Role.SYSTEM, "user" to Role.USER, "assistant" to Role.ASSISTANT)
private val ERROR_KINDS = listOf("invalid_spec", "invalid_input")
private val OPTION_KEYS = listOf("memoryTokens", "memoryMax", "historyTurns", "maxRepairs")
private val STATE_KEYS = listOf("turn", "disposition", "flags", "items", "memories", "history", "used", "usedReactions")

private fun parseScript(v: JsonElement?): List<ScriptEntry> {
    val p = obj(v, "provider")
    shape(p, listOf("script"), emptyList())
    return arr(p["script"], "script").mapIndexed { i, raw ->
        val entry = obj(raw, "script")
        if ("response" !in entry && "error" !in entry) invalid("script entry ${i + 1} of provider $PROVIDER_ID has neither response nor error")
        shape(entry, emptyList(), listOf("response", "error"))
        val response = if ("response" in entry) string(entry["response"], "response") else null
        val error = if ("error" in entry) {
            val err = obj(entry["error"], "error")
            shape(err, listOf("kind"), listOf("retryAfterMs"))
            val name = string(err["kind"], "kind")
            val kind = PROVIDER_ERROR_KINDS[name] ?: invalid("unknown provider error kind: $name")
            val retry = if ("retryAfterMs" in err) err["retryAfterMs"].integral() ?: wrongType("retryAfterMs") else null
            ScriptError(kind, retry)
        } else {
            null
        }
        ScriptEntry(response, error)
    }
}

private fun parseOptions(v: JsonElement?): TurnOptions {
    val o = obj(v, "options")
    shape(o, emptyList(), OPTION_KEYS)
    fun pick(key: String, default: Int): Int = if (key in o) int(o[key], key) else default
    val d = TurnOptions()
    val memoryTokens = pick("memoryTokens", d.memoryTokens)
    val memoryMax = pick("memoryMax", d.memoryMax)
    val historyTurns = pick("historyTurns", d.historyTurns)
    val maxRepairs = pick("maxRepairs", d.maxRepairs)
    return TurnOptions(memoryTokens, memoryMax, historyTurns, maxRepairs)
}

/** The harness builds a trusted state from JSON (the library has no state parser). */
private fun parseState(v: JsonElement?): NpcState {
    val o = obj(v, "state")
    shape(o, STATE_KEYS, emptyList())
    val memories = arr(o["memories"], "memories").map { raw ->
        val m = obj(raw, "memories")
        shape(m, listOf("turn", "text", "importance"), emptyList())
        Memory(int(m["turn"], "turn"), string(m["text"], "text"), int(m["importance"], "importance"))
    }
    val history = arr(o["history"], "history").map { raw ->
        val m = obj(raw, "history")
        shape(m, listOf("role", "content"), emptyList())
        val role = ROLES[string(m["role"], "role")] ?: wrongType("role")
        Message(role, string(m["content"], "content"))
    }
    val turn = int(o["turn"], "turn")
    if (turn < 0) wrongType("turn")
    return NpcState(
        turn = turn,
        disposition = int(o["disposition"], "disposition"),
        flags = strings(o["flags"], "flags"),
        items = strings(o["items"], "items"),
        memories = memories,
        history = history,
        used = strings(o["used"], "used"),
        usedReactions = strings(o["usedReactions"], "usedReactions"),
    )
}

private fun checkExpect(kind: KindSpec, raw: JsonElement?) {
    val exp = obj(raw, "expect")
    if ("error" in exp) {
        shape(exp, if (kind.calls) listOf("error", "calls") else listOf("error"), emptyList())
        val error = obj(exp["error"], "error")
        shape(error, listOf("kind"), emptyList())
        if (string(error["kind"], "kind") !in ERROR_KINDS) wrongType("kind")
        if (kind.calls) int(exp["calls"], "calls")
        return
    }
    if (kind.expect.any { it !in exp }) invalid("expect has neither the keys of its kind nor error")
    shape(exp, kind.expect, emptyList())
}

// ---- JSON of results ------------------------------------------------------------------------------------------------

/** The wire form of a message: `{ role, content }`. */
fun messageJson(m: Message): JsonObject = buildJsonObject {
    put("role", ROLES.entries.first { it.value == m.role }.key)
    put("content", m.content)
}

/** The wire form of a state, keys in contract order. */
fun stateJson(s: NpcState): JsonObject = buildJsonObject {
    put("turn", s.turn)
    put("disposition", s.disposition)
    putJsonArray("flags") { s.flags.forEach { add(it) } }
    putJsonArray("items") { s.items.forEach { add(it) } }
    putJsonArray("memories") {
        for (m in s.memories) addJsonObject {
            put("turn", m.turn)
            put("text", m.text)
            put("importance", m.importance)
        }
    }
    putJsonArray("history") { s.history.forEach { add(messageJson(it)) } }
    putJsonArray("used") { s.used.forEach { add(it) } }
    putJsonArray("usedReactions") { s.usedReactions.forEach { add(it) } }
}

/** The wire form of a turn result; [full] adds `prompt` and `state` (a scenario's `turns` leave them out). */
fun turnResultJson(r: TurnResult, full: Boolean = true): JsonObject = buildJsonObject {
    put("say", r.say)
    put("action", r.action)
    put("requestedAction", r.requestedAction)
    put("source", r.source.wire)
    r.reason?.let { put("reason", it.wire) }
    r.errorKind?.let { put("errorKind", it.wire) }
    r.guardId?.let { put("guardId", it) }
    putJsonArray("reactions") { r.reactions.forEach { add(it) } }
    put("attempts", r.attempts)
    if (full) {
        put("prompt", r.prompt)
        put("state", stateJson(r.state))
    }
}

// ---- running --------------------------------------------------------------------------------------------------------

/** Records every request, then delegates to a fresh [MockProvider]. */
private class RecordingProvider(script: List<ScriptEntry>) : Provider {
    private val mock = MockProvider(PROVIDER_ID, script)
    val requests = mutableListOf<CompletionRequest>()
    override val id: String = PROVIDER_ID

    override suspend fun complete(req: CompletionRequest): CompletionResponse {
        requests += req
        return mock.complete(req)
    }
}

/** Runs a contract fixture. Malformed fixtures fail with `IllegalStateException("invalid fixture: <reason>")`. */
suspend fun runFixture(fixture: Fixture): FixtureRun {
    val fx = obj(fixture.root, "fixture")
    shape(fx, listOf("name", "setup", "expect"), emptyList())
    string(fx["name"], "name")
    val setup = obj(fx["setup"], "setup")
    if ("kind" !in setup) invalid("missing key: kind")
    val kindName = string(setup["kind"], "kind")
    val kind = KINDS[kindName] ?: invalid("unknown setup kind: $kindName")
    shape(setup, listOf("kind") + kind.required, kind.optional)

    // Validate the whole setup before the expectation.
    val phrase = if (kindName == "match") string(setup["phrase"], "phrase") else ""
    val text = if (kindName == "match") string(setup["text"], "text") else ""
    val input = if (kindName == "turn") string(setup["input"], "input") else ""
    val inputs = if (kindName == "scenario") strings(setup["inputs"], "inputs") else emptyList()
    val script = if ("provider" in setup) parseScript(setup["provider"]) else emptyList()
    val state = if ("state" in setup) parseState(setup["state"]) else null
    val options = if ("options" in setup) parseOptions(setup["options"]) else TurnOptions()
    checkExpect(kind, fx["expect"])

    val provider = RecordingProvider(script)
    fun finish(actual: JsonObject) = FixtureRun(actual, provider.requests.toList())

    return try {
        when (kindName) {
            "spec" -> {
                validateSpec(setup["spec"] ?: JsonNull)
                finish(buildJsonObject { put("valid", true) })
            }
            "match" -> finish(buildJsonObject { put("matches", phraseMatches(phrase, text)) })
            "turn" -> {
                val spec = validateSpec(setup["spec"] ?: JsonNull)
                val r = takeTurn(spec, state ?: initialState(spec), input, provider, options)
                finish(
                    buildJsonObject {
                        put("result", turnResultJson(r))
                        putJsonArray("request") { provider.requests.firstOrNull()?.messages?.forEach { add(messageJson(it)) } }
                    },
                )
            }
            else -> {
                val spec = validateSpec(setup["spec"] ?: JsonNull)
                val r = runScenario(spec, inputs, provider, options)
                val last = r.turns.lastOrNull()?.state ?: initialState(spec)
                finish(
                    buildJsonObject {
                        putJsonArray("turns") { r.turns.forEach { add(turnResultJson(it, full = false)) } }
                        putJsonObject("summary") {
                            put("turns", r.summary.turns)
                            put("model", r.summary.model)
                            put("rules", r.summary.rules)
                            put("fallback", r.summary.fallback)
                            putJsonObject("reasons") { for ((reason, n) in r.summary.reasons) put(reason.wire, n) }
                            put("goalReached", r.summary.goalReached)
                        }
                        put("state", stateJson(last))
                    },
                )
            }
        }
    } catch (e: NpcException) {
        finish(
            buildJsonObject {
                putJsonObject("error") { put("kind", e.kind.wire) }
                if (kind.calls) put("calls", provider.requests.size)
            },
        )
    }
}

// ---- comparison -----------------------------------------------------------------------------------------------------

/**
 * Exact deep equality of [want] and [got], reporting each difference with its path: strings unit by unit, numbers by
 * value, booleans, `null`, lists in order, objects with exactly the same keys (in any order).
 */
fun jsonDiff(want: JsonElement, got: JsonElement, path: String = "$", out: MutableList<String> = mutableListOf()): List<String> {
    when {
        want is JsonObject -> {
            if (got !is JsonObject) {
                out += "$path: expected an object but was $got"
            } else {
                for (k in want.keys) if (k !in got) out += "$path.$k: missing (expected ${want[k]})"
                for (k in got.keys) if (k !in want) out += "$path.$k: unexpected (was ${got[k]})"
                for (k in want.keys) if (k in got) jsonDiff(want.getValue(k), got.getValue(k), "$path.$k", out)
            }
        }
        want is JsonArray -> {
            if (got !is JsonArray) {
                out += "$path: expected an array but was $got"
            } else {
                if (want.size != got.size) out += "$path: expected ${want.size} entries but was ${got.size}"
                for (i in 0 until minOf(want.size, got.size)) jsonDiff(want[i], got[i], "$path[$i]", out)
            }
        }
        want is JsonNull -> if (got !is JsonNull) out += "$path: expected null but was $got"
        (want as JsonPrimitive).isString -> if (got.str() != want.content) out += "$path: expected $want but was $got"
        want.content == "true" || want.content == "false" -> {
            val same = got is JsonPrimitive && got !is JsonNull && !got.isString && got.content == want.content
            if (!same) out += "$path: expected $want but was $got"
        }
        else -> {
            val w = want.number()
            val g = got.number()
            if (w == null || g == null || w != g) out += "$path: expected $want but was $got"
        }
    }
    return out
}

/**
 * The failures of a run against its fixture's `expect`, empty when it passes: the outcome must equal `expect`, every
 * request must have only `messages`, and a `turn` result's requests must be `attempts` many, request `k` being the
 * first one followed by `k` (assistant, user) pairs.
 */
fun checkOutcome(fixture: Fixture, run: FixtureRun): List<String> {
    val root = fixture.root as JsonObject
    val expect = root["expect"] as JsonObject
    val out = jsonDiff(expect, run.actual).toMutableList()
    for ((i, req) in run.requests.withIndex()) if (req.maxTokens != null) out += "request $i has a key other than messages"
    if (fixture.kind == "turn" && "error" !in expect) {
        val attempts = ((expect["result"] as? JsonObject)?.get("attempts")).integral()
        if (attempts != run.requests.size.toLong()) out += "expected $attempts request(s) but recorded ${run.requests.size}"
        val first = run.requests.firstOrNull()?.messages.orEmpty()
        for ((k, req) in run.requests.withIndex()) {
            if (req.messages.take(first.size) != first) out += "request $k does not start with the first request's messages"
            val roles = req.messages.drop(first.size).map { it.role }
            val pairs = List(k) { listOf(Role.ASSISTANT, Role.USER) }.flatten()
            if (roles != pairs) out += "request $k: repair messages $roles, expected $pairs"
        }
    }
    return out
}
