package es.sebas1705.ilabs.npc

import es.sebas1705.ilabs.rag.tokenize
import es.sebas1705.ilabs.structured.parseStrict
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Caps of the contract. */
private const val MAX_LIST = 32
private const val MAX_PHRASES = 16
private const val MAX_PHRASE = 80
private const val MAX_FALLBACKS = 8
private const val MAX_NAME = 80
private const val MAX_PERSONA = 600
private const val MAX_TEXT = 400
private const val LIMIT = 100

private fun obj(v: JsonElement?, where: String): JsonObject = v as? JsonObject ?: invalidSpec("$where is not an object")

/** Unknown keys and `null` values, then missing required keys, are all invalid. */
private fun keys(o: JsonObject, required: Set<String>, optional: Set<String>, where: String) {
    for ((k, v) in o) {
        if (k !in required && k !in optional) invalidSpec("unknown key $where.$k")
        if (v is JsonNull) invalidSpec("$where.$k is null")
    }
    for (k in required) if (k !in o) invalidSpec("missing key $where.$k")
}

/** A JSON string: never the text of a number, a boolean or `null`. */
private fun string(v: JsonElement?): String? = (v as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content

/** True when [s] is exactly one RFC 8259 number literal (a hand scan: no regular expression). */
internal fun isJsonNumberLiteral(s: String): Boolean {
    var i = 0
    val n = s.length
    fun digits(): Int {
        val start = i
        while (i < n && s[i] in '0'..'9') i++
        return i - start
    }
    if (i < n && s[i] == '-') i++
    if (i >= n) return false
    if (s[i] == '0') i++ else if (s[i] in '1'..'9') digits() else return false
    if (i < n && s[i] == '.') {
        i++
        if (digits() == 0) return false
    }
    if (i < n && (s[i] == 'e' || s[i] == 'E')) {
        i++
        if (i < n && (s[i] == '+' || s[i] == '-')) i++
        if (digits() == 0) return false
    }
    return i == n
}

/**
 * The IEEE-754 double value of a JSON number (what `JSON.parse` gives), or null for anything else: strings, booleans,
 * `null` and primitives whose text is not a JSON number literal (`NaN`, `Infinity`).
 */
internal fun jsonNumber(v: JsonElement?): Double? {
    val p = v as? JsonPrimitive ?: return null
    if (p is JsonNull || p.isString) return null
    val text = p.content
    if (!isJsonNumberLiteral(text)) return null
    return text.toDouble()
}

/** An integral JSON number in `[lo, hi]`, decided on its double value; `-0` becomes `0`. */
private fun int(v: JsonElement?, lo: Int, hi: Int, where: String): Int {
    val d = jsonNumber(v) ?: invalidSpec("$where is not an integer")
    if (d.isNaN() || d.isInfinite() || d != kotlin.math.floor(d)) invalidSpec("$where is not an integer")
    if (d < lo.toDouble() || d > hi.toDouble()) invalidSpec("$where is out of range")
    return d.toInt()
}

private fun bool(v: JsonElement?, where: String): Boolean {
    val p = v as? JsonPrimitive
    if (p == null || p is JsonNull || p.isString) invalidSpec("$where is not a boolean")
    return when (p.content) {
        "true" -> true
        "false" -> false
        else -> invalidSpec("$where is not a boolean")
    }
}

/** A non-blank string of at most [max] code points (measured on the string as given). */
private fun text(v: JsonElement?, max: Int, where: String): String {
    val s = string(v) ?: invalidSpec("$where is not a string")
    if (isBlank(s)) invalidSpec("$where is empty")
    if (codePointsUpTo(s, max) > max) invalidSpec("$where is longer than $max")
    return s
}

private fun idName(v: JsonElement?, where: String): String {
    val s = string(v)
    if (s == null || !isIdName(s)) invalidSpec("$where is not a valid id")
    return s
}

private fun list(v: JsonElement?, max: Int, where: String): JsonArray {
    val a = v as? JsonArray ?: invalidSpec("$where is not an array")
    if (a.size > max) invalidSpec("$where has more than $max entries")
    return a
}

/** A list of distinct names. */
private fun names(v: JsonElement?, where: String): List<String> {
    val out = list(v, MAX_LIST, where).mapIndexed { i, n -> idName(n, "$where[$i]") }
    if (out.toSet().size != out.size) invalidSpec("$where has a duplicate")
    return out
}

private fun uniqueIds(ids: List<String>, where: String) {
    val seen = HashSet<String>()
    for (id in ids) if (!seen.add(id)) invalidSpec("duplicate id $id in $where")
}

private val CONDITION_KEYS = setOf("minDisposition", "maxDisposition", "flags", "missingFlags", "items", "missingItems")
private val EFFECTS_KEYS = setOf("disposition", "addFlags", "removeFlags", "addItems", "removeItems")

private fun condition(v: JsonElement?, where: String): Condition {
    val o = obj(v, where)
    keys(o, emptySet(), CONDITION_KEYS, where)
    return Condition(
        minDisposition = o["minDisposition"]?.let { int(it, -LIMIT, LIMIT, "$where.minDisposition") },
        maxDisposition = o["maxDisposition"]?.let { int(it, -LIMIT, LIMIT, "$where.maxDisposition") },
        flags = o["flags"]?.let { names(it, "$where.flags") },
        missingFlags = o["missingFlags"]?.let { names(it, "$where.missingFlags") },
        items = o["items"]?.let { names(it, "$where.items") },
        missingItems = o["missingItems"]?.let { names(it, "$where.missingItems") },
    )
}

private fun effects(v: JsonElement?, where: String): Effects {
    val o = obj(v, where)
    keys(o, emptySet(), EFFECTS_KEYS, where)
    return Effects(
        disposition = o["disposition"]?.let { int(it, -LIMIT, LIMIT, "$where.disposition") },
        addFlags = o["addFlags"]?.let { names(it, "$where.addFlags") },
        removeFlags = o["removeFlags"]?.let { names(it, "$where.removeFlags") },
        addItems = o["addItems"]?.let { names(it, "$where.addItems") },
        removeItems = o["removeItems"]?.let { names(it, "$where.removeItems") },
    )
}

private fun memory(v: JsonElement?, where: String): MemorySpec {
    val o = obj(v, where)
    keys(o, setOf("text", "importance"), emptySet(), where)
    return MemorySpec(text(o["text"], MAX_TEXT, "$where.text"), int(o["importance"], 1, 5, "$where.importance"))
}

/** Reaction and guard phrases; a guard phrase must also keep a token once the guard-ignored code points are removed. */
private fun phrases(v: JsonElement?, where: String, guard: Boolean): List<String> {
    val out = list(v, MAX_PHRASES, where).mapIndexed { i, p ->
        val s = string(p) ?: invalidSpec("$where[$i] is not a string")
        if (codePointsUpTo(s, MAX_PHRASE) > MAX_PHRASE) invalidSpec("$where[$i] is longer than $MAX_PHRASE")
        if (tokenize(s).isEmpty()) invalidSpec("$where[$i] has no token")
        if (guard && tokenize(stripGuardIgnored(s)).isEmpty()) invalidSpec("$where[$i] has no token without the guard-ignored code points")
        s
    }
    if (out.isEmpty()) invalidSpec("$where is empty")
    return out
}

private fun fact(v: JsonElement, where: String): Fact {
    val o = obj(v, where)
    keys(o, setOf("id", "text"), setOf("when"), where)
    return Fact(
        id = idName(o["id"], "$where.id"),
        text = text(o["text"], MAX_TEXT, "$where.text"),
        condition = o["when"]?.let { condition(it, "$where.when") },
    )
}

private fun action(v: JsonElement, where: String): Action {
    val o = obj(v, where)
    keys(o, setOf("id", "description"), setOf("when", "effects", "once", "refusal", "memory"), where)
    val id = idName(o["id"], "$where.id")
    if (id == "none") invalidSpec("$where.id is none")
    return Action(
        id = id,
        description = text(o["description"], MAX_TEXT, "$where.description"),
        condition = o["when"]?.let { condition(it, "$where.when") },
        effects = o["effects"]?.let { effects(it, "$where.effects") },
        once = o["once"]?.let { bool(it, "$where.once") },
        refusal = o["refusal"]?.let { text(it, MAX_TEXT, "$where.refusal") },
        memory = o["memory"]?.let { memory(it, "$where.memory") },
    )
}

private fun reaction(v: JsonElement, where: String): Reaction {
    val o = obj(v, where)
    keys(o, setOf("id", "phrases"), setOf("when", "once", "effects", "memory"), where)
    return Reaction(
        id = idName(o["id"], "$where.id"),
        phrases = phrases(o["phrases"], "$where.phrases", guard = false),
        condition = o["when"]?.let { condition(it, "$where.when") },
        once = o["once"]?.let { bool(it, "$where.once") },
        effects = o["effects"]?.let { effects(it, "$where.effects") },
        memory = o["memory"]?.let { memory(it, "$where.memory") },
    )
}

private fun guard(v: JsonElement, where: String): Guard {
    val o = obj(v, where)
    keys(o, setOf("id", "phrases", "unless"), emptySet(), where)
    return Guard(
        id = idName(o["id"], "$where.id"),
        phrases = phrases(o["phrases"], "$where.phrases", guard = true),
        unless = condition(o["unless"], "$where.unless"),
    )
}

private fun <T> entries(v: JsonElement?, where: String, parse: (JsonElement, String) -> T): List<T> =
    list(v, MAX_LIST, where).mapIndexed { i, e -> parse(e, "$where[$i]") }

private val SPEC_REQUIRED = setOf("id", "name", "persona", "disposition", "facts", "actions", "reactions", "guards", "fallbacks")
private val DISPOSITION_KEYS = setOf("start", "min", "max")

/**
 * Validates a parsed JSON value and returns the typed spec (integral numbers as integers, `-0` as `0`). Throws
 * `NpcException(INVALID_SPEC)` on the first violation found (which one is not pinned). See `contracts/npc/README.md`.
 */
fun validateSpec(value: JsonElement): NpcSpec {
    val o = obj(value, "spec")
    keys(o, SPEC_REQUIRED, setOf("goalFlag"), "spec")
    val d = obj(o["disposition"], "disposition")
    keys(d, DISPOSITION_KEYS, emptySet(), "disposition")
    val disposition = Disposition(
        start = int(d["start"], -LIMIT, LIMIT, "disposition.start"),
        min = int(d["min"], -LIMIT, LIMIT, "disposition.min"),
        max = int(d["max"], -LIMIT, LIMIT, "disposition.max"),
    )
    if (!(disposition.min <= disposition.start && disposition.start <= disposition.max)) {
        invalidSpec("disposition is not min <= start <= max")
    }

    val facts = entries(o["facts"], "facts", ::fact)
    val actions = entries(o["actions"], "actions", ::action)
    val reactions = entries(o["reactions"], "reactions", ::reaction)
    val guards = entries(o["guards"], "guards", ::guard)
    uniqueIds(facts.map { it.id }, "facts")
    uniqueIds(actions.map { it.id }, "actions")
    uniqueIds(reactions.map { it.id }, "reactions")
    uniqueIds(guards.map { it.id }, "guards")

    val fallbacks = list(o["fallbacks"], MAX_FALLBACKS, "fallbacks").mapIndexed { i, f -> text(f, MAX_TEXT, "fallbacks[$i]") }
    if (fallbacks.isEmpty()) invalidSpec("fallbacks is empty")

    // A line the rules may show instead of the model's must never trip a guard, with the guard matching of `takeTurn`
    // step 8 (the phrase matches the line in any of the four forms: as written, or both stripped the same way).
    val guardPhrases = guards.flatMap { it.phrases }
    val lines = fallbacks + actions.mapNotNull { it.refusal }
    for (line in lines) {
        val lineText = guardText(line)
        if (guardPhrases.any { guardPhraseMatches(it, lineText) }) invalidSpec("a fallback or refusal line matches a guard phrase")
    }

    return NpcSpec(
        id = idName(o["id"], "id"),
        name = text(o["name"], MAX_NAME, "name"),
        persona = text(o["persona"], MAX_PERSONA, "persona"),
        goalFlag = o["goalFlag"]?.let { idName(it, "goalFlag") },
        disposition = disposition,
        facts = facts,
        actions = actions,
        reactions = reactions,
        guards = guards,
        fallbacks = fallbacks,
    )
}

/** [validateSpec] of a JSON text, parsed strictly first; text that is not strict JSON is `invalid_spec`. */
fun validateSpec(json: String): NpcSpec = validateSpec(parseStrict(json) ?: invalidSpec("not strict JSON"))
