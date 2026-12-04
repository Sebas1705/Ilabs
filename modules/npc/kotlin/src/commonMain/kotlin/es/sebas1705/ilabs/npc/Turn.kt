package es.sebas1705.ilabs.npc

import es.sebas1705.ilabs.context.estimateTokens
import es.sebas1705.ilabs.providers.CompletionRequest
import es.sebas1705.ilabs.providers.CompletionResponse
import es.sebas1705.ilabs.providers.ErrorKind
import es.sebas1705.ilabs.providers.Message
import es.sebas1705.ilabs.providers.Provider
import es.sebas1705.ilabs.providers.ProviderException
import es.sebas1705.ilabs.providers.Role
import es.sebas1705.ilabs.rag.tokenize
import es.sebas1705.ilabs.structured.StructuredException
import es.sebas1705.ilabs.structured.StructuredOptions
import es.sebas1705.ilabs.structured.structured
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** The second line of the prompt, verbatim. */
const val PROMPT_REPLY_LINE = "Reply with one JSON object: {\"say\": \"<your reply, at most 400 characters>\", \"action\": \"<action id or none>\"}"

/** The schema given to `structured()`. `action` is read separately, so the rules can reject it. */
val SAY_SCHEMA: JsonObject = buildJsonObject {
    put("type", "object")
    putJsonArray("required") { add("say") }
    putJsonObject("properties") {
        putJsonObject("say") {
            put("type", "string")
            put("minLength", 1)
            put("maxLength", 400)
        }
    }
}

private const val MAX_INPUT = 500
private const val MAX_MEMORIES = 64
private const val MAX_HISTORY = 40
private const val NOTHING = "- nothing"

/** The state before the first turn. */
fun initialState(spec: NpcSpec): NpcState =
    NpcState(0, spec.disposition.start, emptyList(), emptyList(), emptyList(), emptyList(), emptyList(), emptyList())

/** The parts of the state that rules change. Every step builds a new value; lists are never shared mutably. */
private data class Work(val disposition: Int, val flags: List<String>, val items: List<String>, val memories: List<Memory>)

private fun holds(c: Condition?, disposition: Int, flags: List<String>, items: List<String>): Boolean {
    if (c == null) return true
    if (c.minDisposition != null && disposition < c.minDisposition) return false
    if (c.maxDisposition != null && disposition > c.maxDisposition) return false
    if (c.flags != null && !c.flags.all { it in flags }) return false
    if (c.missingFlags != null && c.missingFlags.any { it in flags }) return false
    if (c.items != null && !c.items.all { it in items }) return false
    if (c.missingItems != null && c.missingItems.any { it in items }) return false
    return true
}

private fun holds(c: Condition?, s: NpcState): Boolean = holds(c, s.disposition, s.flags, s.items)

private fun holds(c: Condition?, w: Work): Boolean = holds(c, w.disposition, w.flags, w.items)

private fun addAll(list: List<String>, names: List<String>?): List<String> {
    if (names == null) return list
    val out = list.toMutableList()
    for (n in names) if (n !in out) out += n
    return out
}

private fun removeAll(list: List<String>, names: List<String>?): List<String> =
    if (names == null) list else list.filter { it !in names }

/** One effect: delta then clamp, additions, then removals. */
private fun apply(w: Work, e: Effects?, spec: NpcSpec): Work {
    if (e == null) return w
    // Long: a trusted state built by hand may hold any Int disposition.
    val raw = w.disposition.toLong() + (e.disposition ?: 0)
    val disposition = minOf(spec.disposition.max.toLong(), maxOf(spec.disposition.min.toLong(), raw)).toInt()
    val flags = removeAll(addAll(w.flags, e.addFlags), e.removeFlags)
    val items = removeAll(addAll(w.items, e.addItems), e.removeItems)
    return w.copy(disposition = disposition, flags = flags, items = items)
}

private fun remember(w: Work, turn: Int, m: MemorySpec?): Work =
    if (m == null) w else w.copy(memories = w.memories + Memory(turn, m.text, m.importance))

private class Ranked(val memory: Memory, val position: Int, val overlap: Int)

/** Memory selection over the memories that existed before the turn; kept ones in their original order. */
private fun selectMemories(memories: List<Memory>, inputTokens: List<String>, o: TurnOptions): List<Memory> {
    val wanted = inputTokens.toSet()
    val ranked = memories.mapIndexed { position, m ->
        val present = tokenize(m.text).toSet()
        Ranked(m, position, wanted.count { it in present })
    }.sortedWith(
        compareByDescending<Ranked> { it.overlap }
            .thenByDescending { it.memory.importance }
            .thenByDescending { it.memory.turn }
            .thenByDescending { it.position },
    )
    val kept = mutableListOf<Ranked>()
    var tokens = 0L
    for (r in ranked) {
        val cost = estimateTokens(r.memory.text)
        if (kept.size + 1 <= o.memoryMax && tokens + cost <= o.memoryTokens) {
            kept += r
            tokens += cost
        }
    }
    return kept.sortedBy { it.position }.map { it.memory }
}

private fun buildPrompt(spec: NpcSpec, disposition: Int, facts: List<String>, memories: List<String>, actions: List<Action>): String {
    fun section(lines: List<String>): List<String> = lines.ifEmpty { listOf(NOTHING) }
    val lines = mutableListOf(
        "You are ${spec.name}. ${spec.persona}",
        PROMPT_REPLY_LINE,
        "Disposition toward the player: $disposition (from ${spec.disposition.min} to ${spec.disposition.max}).",
        "Facts you know:",
    )
    lines += section(facts.map { "- $it" })
    lines += "Things you remember:"
    lines += section(memories.map { "- $it" })
    lines += "Actions you may take:"
    lines += section(actions.map { "- ${it.id}: ${it.description}" })
    return lines.joinToString("\n")
}

/** Trims JSON whitespace and checks 1..500 code points; else `NpcException(INVALID_INPUT)`. */
private fun checkInput(input: String): String {
    val trimmed = trimJson(input)
    val n = codePointsUpTo(trimmed, MAX_INPUT)
    if (n < 1 || n > MAX_INPUT) invalidInput("input must be 1 to $MAX_INPUT code points after trimming")
    return trimmed
}

private sealed interface Outcome {
    data object InvalidOutput : Outcome

    data class Failed(val errorKind: ErrorKind) : Outcome

    data class Reply(val say: String, val value: JsonObject) : Outcome
}

/**
 * Counts every `complete` call, a failing one included (`structured` does not report attempts on a provider error), and
 * keeps what the inner provider threw: a `StructuredException` of its own is not the repair loop's verdict.
 */
private class CountingProvider(private val inner: Provider) : Provider {
    var calls = 0
        private set
    var thrown: StructuredException? = null
        private set
    override val id: String get() = inner.id

    override suspend fun complete(req: CompletionRequest): CompletionResponse {
        calls++
        try {
            return inner.complete(req)
        } catch (e: StructuredException) {
            thrown = e
            throw e
        }
    }
}

private suspend fun askModel(provider: CountingProvider, messages: List<Message>, maxRepairs: Int): Outcome =
    try {
        val r = structured(provider, CompletionRequest(messages), SAY_SCHEMA, StructuredOptions(maxRepairs))
        // The schema guarantees an object whose `say` is a string.
        val value = r.value as JsonObject
        val say = trimJson((value["say"] as JsonPrimitive).content)
        if (say.isEmpty()) Outcome.InvalidOutput else Outcome.Reply(say, value)
    } catch (e: StructuredException) {
        if (e === provider.thrown) throw e
        Outcome.InvalidOutput
    } catch (e: ProviderException) {
        // A provider that turns a cancellation into a provider error must not produce a fallback turn.
        currentCoroutineContext().ensureActive()
        Outcome.Failed(e.kind)
    }

/**
 * Plays one turn. See `contracts/npc/README.md` for every rule. Never mutates its arguments. Assumes a spec returned by
 * [validateSpec] (a hand-built one may break the rules, for example with no fallback line). Cancellation propagates:
 * a cancelled caller never gets a fallback turn.
 */
suspend fun takeTurn(spec: NpcSpec, state: NpcState, input: String, provider: Provider, options: TurnOptions = TurnOptions()): TurnResult {
    val said = checkInput(input)
    // A snapshot of the state's lists, so a caller or provider that changes them during the model call changes nothing.
    val snapshot = state.copy(
        flags = state.flags.toList(),
        items = state.items.toList(),
        memories = state.memories.toList(),
        history = state.history.toList(),
        used = state.used.toList(),
        usedReactions = state.usedReactions.toList(),
    )
    return turnOn(spec, snapshot, said, provider, options)
}

private suspend fun turnOn(spec: NpcSpec, state: NpcState, said: String, provider: Provider, options: TurnOptions): TurnResult {
    val turn = state.turn + 1
    val inputTokens = tokenize(said)

    // 2. Reactions: decided on the state before the turn, applied in spec order.
    val fired = spec.reactions.filter { r ->
        anyPhraseMatches(r.phrases, inputTokens) && holds(r.condition, state) && !(r.once == true && r.id in state.usedReactions)
    }
    var work = Work(state.disposition, state.flags.toList(), state.items.toList(), state.memories.toList())
    val usedReactions = state.usedReactions.toMutableList()
    for (r in fired) {
        work = remember(apply(work, r.effects, spec), turn, r.memory)
        if (r.once == true && r.id !in usedReactions) usedReactions += r.id
    }

    // 3. Knowledge and actions, on the state after the reactions.
    val facts = spec.facts.filter { holds(it.condition, work) }.map { it.text }
    val available = spec.actions.filter { holds(it.condition, work) && !(it.once == true && it.id in state.used) }

    // 4-5. Memories and prompt.
    val memories = selectMemories(state.memories, inputTokens, options).map { it.text }
    val prompt = buildPrompt(spec, work.disposition, facts, memories, available)
    val historyCount = minOf(state.history.size.toLong(), options.historyTurns.toLong() * 2).toInt()
    val messages = buildList {
        add(Message(Role.SYSTEM, prompt))
        addAll(state.history.takeLast(historyCount))
        add(Message(Role.USER, said))
    }

    // 6. Model.
    val counting = CountingProvider(provider)
    val outcome = askModel(counting, messages, options.maxRepairs)
    // A cancelled caller never gets a turn, even from a provider that never suspends.
    currentCoroutineContext().ensureActive()
    // `turn >= 1` for every state `initialState` and `takeTurn` build; the floor modulo keeps a hand-built one in range.
    val n = spec.fallbacks.size
    val fallbackLine = spec.fallbacks[((turn - 1) % n + n) % n]

    var say = fallbackLine
    var applied: String? = null
    var requested: String? = null
    var source = TurnSource.FALLBACK
    var reason: TurnReason? = null
    var errorKind: ErrorKind? = null
    var guardId: String? = null
    var used = state.used.toList()

    when (outcome) {
        Outcome.InvalidOutput -> reason = TurnReason.INVALID_OUTPUT
        is Outcome.Failed -> {
            reason = TurnReason.PROVIDER_ERROR
            errorKind = outcome.errorKind
        }
        is Outcome.Reply -> {
            // 7. Action. A non-string value is never compared by its text.
            val proposed = outcome.value["action"]
            val proposedString = (proposed as? JsonPrimitive)?.takeIf { it !is JsonNull && it.isString }?.content
            val none = proposed == null || proposed is JsonNull || proposedString == "" || proposedString == "none"
            val action = if (none || proposedString == null) null else spec.actions.firstOrNull { it.id == proposedString }
            if (!none && action == null) {
                source = TurnSource.RULES
                reason = TurnReason.UNKNOWN_ACTION
            } else if (action != null && available.none { it.id == action.id }) {
                source = TurnSource.RULES
                reason = TurnReason.NOT_ALLOWED
                requested = action.id
                say = action.refusal ?: fallbackLine
            } else {
                // 8. Guards, on a copy with the accepted action's effects.
                requested = action?.id
                val copy = apply(work, action?.effects, spec)
                // A phrase blocks when it matches as written OR with both sides stripped of the guard-ignored code points.
                val sayText = guardText(outcome.say)
                val guard = spec.guards.firstOrNull { g -> g.phrases.any { guardPhraseMatches(it, sayText) } && !holds(g.unless, copy) }
                if (guard != null) {
                    source = TurnSource.RULES
                    reason = TurnReason.GUARDED
                    guardId = guard.id
                } else {
                    // 9. The model's turn stands.
                    source = TurnSource.MODEL
                    say = outcome.say
                    work = copy
                    if (action != null) {
                        applied = action.id
                        if (action.id !in used) used = used + action.id
                        work = remember(work, turn, action.memory)
                    }
                }
            }
        }
    }

    // 10. New state.
    val next = NpcState(
        turn = turn,
        disposition = work.disposition,
        flags = work.flags,
        items = work.items,
        memories = work.memories.takeLast(MAX_MEMORIES),
        history = (state.history + Message(Role.USER, said) + Message(Role.ASSISTANT, say)).takeLast(MAX_HISTORY),
        used = used,
        usedReactions = usedReactions.toList(),
    )
    return TurnResult(
        say = say,
        action = applied,
        requestedAction = requested,
        source = source,
        reason = reason,
        errorKind = errorKind,
        guardId = guardId,
        reactions = fired.map { it.id },
        attempts = counting.calls,
        prompt = prompt,
        state = next,
    )
}
