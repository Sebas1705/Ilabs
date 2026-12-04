package es.sebas1705.ilabs.npc

import es.sebas1705.ilabs.providers.Provider
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Takes the turns in order from the initial state with one provider. Options are checked when [TurnOptions] is built,
 * so before the first turn; an `invalid_input` (or any other error) propagates and discards the turns already taken.
 * Cancellation is checked before every turn, so a cancelled scenario stops even with a provider that never suspends.
 */
suspend fun runScenario(spec: NpcSpec, inputs: List<String>, provider: Provider, options: TurnOptions = TurnOptions()): ScenarioResult {
    var state = initialState(spec)
    val turns = mutableListOf<TurnResult>()
    for (input in inputs) {
        currentCoroutineContext().ensureActive()
        val r = takeTurn(spec, state, input, provider, options)
        turns += r
        state = r.state
    }
    val reasons = LinkedHashMap<TurnReason, Int>()
    for (t in turns) t.reason?.let { reasons[it] = (reasons[it] ?: 0) + 1 }
    val summary = ScenarioSummary(
        turns = turns.size,
        model = turns.count { it.source == TurnSource.MODEL },
        rules = turns.count { it.source == TurnSource.RULES },
        fallback = turns.count { it.source == TurnSource.FALLBACK },
        reasons = reasons,
        goalReached = spec.goalFlag != null && spec.goalFlag in state.flags,
    )
    return ScenarioResult(turns.toList(), summary)
}
