import type { ErrorKind, Message } from "@ilabs/providers";

/** All present keys must hold; `{}` always holds. Flag and item names are ids. */
export interface Condition {
  minDisposition?: number;
  maxDisposition?: number;
  flags?: string[];
  missingFlags?: string[];
  items?: string[];
  missingItems?: string[];
}

/** `disposition` is a delta. Additions apply before removals; the disposition is clamped to the spec range. */
export interface Effects {
  disposition?: number;
  addFlags?: string[];
  removeFlags?: string[];
  addItems?: string[];
  removeItems?: string[];
}

export interface MemorySpec {
  text: string;
  importance: number;
}

export interface Fact {
  id: string;
  text: string;
  when?: Condition;
}

export interface Action {
  id: string;
  description: string;
  when?: Condition;
  effects?: Effects;
  once?: boolean;
  refusal?: string;
  memory?: MemorySpec;
}

export interface Reaction {
  id: string;
  phrases: string[];
  when?: Condition;
  once?: boolean;
  effects?: Effects;
  memory?: MemorySpec;
}

export interface Guard {
  id: string;
  phrases: string[];
  unless: Condition;
}

/** A validated character (see `validateSpec`). */
export interface NpcSpec {
  id: string;
  name: string;
  persona: string;
  goalFlag?: string;
  disposition: { start: number; min: number; max: number };
  facts: Fact[];
  actions: Action[];
  reactions: Reaction[];
  guards: Guard[];
  fallbacks: string[];
}

export interface Memory {
  turn: number;
  text: string;
  importance: number;
}

/** Trusted game state: built by `initialState` and `takeTurn` only. Never mutated by the library. */
export interface NpcState {
  turn: number;
  disposition: number;
  flags: string[];
  items: string[];
  memories: Memory[];
  history: Message[];
  used: string[];
  usedReactions: string[];
}

export interface TurnOptions {
  /** Token budget of the remembered memories (`estimateTokens` of their texts). Default 120. */
  memoryTokens?: number;
  /** Maximum number of remembered memories. Default 5. */
  memoryMax?: number;
  /** History turns (two messages each) sent before the input. Default 4. */
  historyTurns?: number;
  /** Repair calls of `structured()`. Default 1. */
  maxRepairs?: number;
}

export type TurnSource = "model" | "rules" | "fallback";
export type TurnReason = "invalid_output" | "provider_error" | "unknown_action" | "not_allowed" | "guarded";

export interface TurnResult {
  say: string;
  /** The applied action id, or `null`. */
  action: string | null;
  /** The proposed action when it is an action id of the spec (never raw model text), else `null`. */
  requestedAction: string | null;
  source: TurnSource;
  reason?: TurnReason;
  errorKind?: ErrorKind;
  guardId?: string;
  /** Ids of the reactions that fired, in spec order. */
  reactions: string[];
  /** Provider calls made. */
  attempts: number;
  /** The system message sent to the model. */
  prompt: string;
  state: NpcState;
}

export interface ScenarioSummary {
  turns: number;
  model: number;
  rules: number;
  fallback: number;
  /** Count per reason that occurred (reasons that never occurred are absent). */
  reasons: Partial<Record<TurnReason, number>>;
  goalReached: boolean;
}

export interface ScenarioResult {
  turns: TurnResult[];
  summary: ScenarioSummary;
}
