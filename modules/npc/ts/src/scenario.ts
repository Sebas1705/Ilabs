import type { Provider } from "@ilabs/providers";
import { initialState, resolveOptions, turnWith } from "./turn.js";
import type { NpcSpec, ScenarioResult, ScenarioSummary, TurnOptions, TurnResult } from "./types.js";

/**
 * Takes the turns in order from the initial state with one provider. Options are checked before the first turn;
 * an `invalid_input` (or any other error) propagates and discards the turns already taken.
 */
export async function runScenario(spec: NpcSpec, inputs: readonly string[], provider: Provider, options?: TurnOptions): Promise<ScenarioResult> {
  const resolved = resolveOptions(options);
  let state = initialState(spec);
  const turns: TurnResult[] = [];
  for (const input of inputs) {
    const r = await turnWith(spec, state, input, provider, resolved);
    turns.push(r);
    state = r.state;
  }
  const summary: ScenarioSummary = { turns: turns.length, model: 0, rules: 0, fallback: 0, reasons: {}, goalReached: false };
  for (const t of turns) {
    summary[t.source]++;
    if (t.reason !== undefined) summary.reasons[t.reason] = (summary.reasons[t.reason] ?? 0) + 1;
  }
  summary.goalReached = spec.goalFlag !== undefined && state.flags.includes(spec.goalFlag);
  return { turns, summary };
}
