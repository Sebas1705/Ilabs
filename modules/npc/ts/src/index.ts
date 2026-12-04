export { NpcError, type NpcErrorKind } from "./errors.js";
export type {
  Action,
  Condition,
  Effects,
  Fact,
  Guard,
  Memory,
  MemorySpec,
  NpcSpec,
  NpcState,
  Reaction,
  ScenarioResult,
  ScenarioSummary,
  TurnOptions,
  TurnReason,
  TurnResult,
  TurnSource,
} from "./types.js";
export { validateSpec } from "./spec.js";
export { phraseMatches } from "./match.js";
export { initialState, takeTurn, PROMPT_REPLY_LINE, SAY_SCHEMA } from "./turn.js";
export { runScenario } from "./scenario.js";
export { runFixture, type Fixture, type FixtureRun } from "./contract.js";
