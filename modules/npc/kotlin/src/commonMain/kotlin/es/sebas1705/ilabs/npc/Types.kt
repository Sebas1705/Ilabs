package es.sebas1705.ilabs.npc

import es.sebas1705.ilabs.providers.ErrorKind
import es.sebas1705.ilabs.providers.Message

/** All present keys must hold; an empty condition always holds. Flag and item names are ids. */
data class Condition(
    val minDisposition: Int? = null,
    val maxDisposition: Int? = null,
    val flags: List<String>? = null,
    val missingFlags: List<String>? = null,
    val items: List<String>? = null,
    val missingItems: List<String>? = null,
)

/** [disposition] is a delta. Additions apply before removals; the disposition is clamped to the spec range. */
data class Effects(
    val disposition: Int? = null,
    val addFlags: List<String>? = null,
    val removeFlags: List<String>? = null,
    val addItems: List<String>? = null,
    val removeItems: List<String>? = null,
)

/** A memory a reaction or an action appends: [importance] is 1 to 5. */
data class MemorySpec(val text: String, val importance: Int)

/** [condition] is the spec's `when` (absent: always visible). */
data class Fact(val id: String, val text: String, val condition: Condition? = null)

/** [condition] is the spec's `when` (absent: always available). */
data class Action(
    val id: String,
    val description: String,
    val condition: Condition? = null,
    val effects: Effects? = null,
    val once: Boolean? = null,
    val refusal: String? = null,
    val memory: MemorySpec? = null,
)

/** [condition] is the spec's `when` (absent: always armed). */
data class Reaction(
    val id: String,
    val phrases: List<String>,
    val condition: Condition? = null,
    val once: Boolean? = null,
    val effects: Effects? = null,
    val memory: MemorySpec? = null,
)

data class Guard(val id: String, val phrases: List<String>, val unless: Condition)

data class Disposition(val start: Int, val min: Int, val max: Int)

/**
 * A validated character (see [validateSpec]): [takeTurn] and [runScenario] assume one. Lists are read-only views: do
 * not mutate them.
 */
data class NpcSpec(
    val id: String,
    val name: String,
    val persona: String,
    val goalFlag: String? = null,
    val disposition: Disposition,
    val facts: List<Fact>,
    val actions: List<Action>,
    val reactions: List<Reaction>,
    val guards: List<Guard>,
    val fallbacks: List<String>,
)

data class Memory(val turn: Int, val text: String, val importance: Int)

/**
 * Trusted game state: built by [initialState] and [takeTurn] only. Lists are read-only views: do not mutate them
 * (a cast to a mutable list would succeed). [takeTurn] copies them when it starts, so a change during the model call
 * does not reach the turn.
 */
data class NpcState(
    val turn: Int,
    val disposition: Int,
    val flags: List<String>,
    val items: List<String>,
    val memories: List<Memory>,
    val history: List<Message>,
    val used: List<String>,
    val usedReactions: List<String>,
)

/**
 * Options of [takeTurn] and [runScenario]. Each is an integer from 0 to `Int.MAX_VALUE`; a negative value is an
 * `IllegalArgumentException` at construction, so before any input check or provider call.
 */
data class TurnOptions(
    /** Token budget of the remembered memories (`estimateTokens` of their texts). */
    val memoryTokens: Int = 120,
    /** Maximum number of remembered memories. */
    val memoryMax: Int = 5,
    /** History turns (two messages each) sent before the input. */
    val historyTurns: Int = 4,
    /** Repair calls of `structured()`. */
    val maxRepairs: Int = 1,
) {
    init {
        require(memoryTokens >= 0) { "memoryTokens must be an integer from 0 to ${Int.MAX_VALUE}, got $memoryTokens" }
        require(memoryMax >= 0) { "memoryMax must be an integer from 0 to ${Int.MAX_VALUE}, got $memoryMax" }
        require(historyTurns >= 0) { "historyTurns must be an integer from 0 to ${Int.MAX_VALUE}, got $historyTurns" }
        require(maxRepairs >= 0) { "maxRepairs must be an integer from 0 to ${Int.MAX_VALUE}, got $maxRepairs" }
    }
}

enum class TurnSource(val wire: String) {
    MODEL("model"),
    RULES("rules"),
    FALLBACK("fallback"),
}

enum class TurnReason(val wire: String) {
    INVALID_OUTPUT("invalid_output"),
    PROVIDER_ERROR("provider_error"),
    UNKNOWN_ACTION("unknown_action"),
    NOT_ALLOWED("not_allowed"),
    GUARDED("guarded"),
}

data class TurnResult(
    val say: String,
    /** The applied action id, or null. */
    val action: String?,
    /** The proposed action when it is an action id of the spec (never raw model text), else null. */
    val requestedAction: String?,
    val source: TurnSource,
    /** Non-null exactly when [source] is not [TurnSource.MODEL]. */
    val reason: TurnReason?,
    /** Non-null exactly with [TurnReason.PROVIDER_ERROR]. */
    val errorKind: ErrorKind?,
    /** Non-null exactly with [TurnReason.GUARDED]. */
    val guardId: String?,
    /** Ids of the reactions that fired, in spec order. */
    val reactions: List<String>,
    /** Provider calls made. */
    val attempts: Int,
    /** The system message sent to the model. */
    val prompt: String,
    val state: NpcState,
)

data class ScenarioSummary(
    val turns: Int,
    val model: Int,
    val rules: Int,
    val fallback: Int,
    /** Count per reason that occurred (reasons that never occurred are absent). */
    val reasons: Map<TurnReason, Int>,
    val goalReached: Boolean,
)

data class ScenarioResult(val turns: List<TurnResult>, val summary: ScenarioSummary)
