import { estimateTokens } from "@ilabs/context";
import { ProviderError, type ErrorKind, type Message, type Provider } from "@ilabs/providers";
import { tokenize } from "@ilabs/rag";
import { StructuredError, structured, type Schema } from "@ilabs/structured";
import { NpcError } from "./errors.js";
import { anyPhraseMatches, guardPhraseMatches, guardText } from "./match.js";
import { codePointsUpTo, trimJson } from "./text.js";
import type { Action, Condition, Effects, Memory, NpcSpec, NpcState, TurnOptions, TurnReason, TurnResult } from "./types.js";

/** The second line of the prompt, verbatim. */
export const PROMPT_REPLY_LINE = 'Reply with one JSON object: {"say": "<your reply, at most 400 characters>", "action": "<action id or none>"}';

/** The schema given to `structured()`. `action` is read separately, so the rules can reject it. */
export const SAY_SCHEMA: Schema = { type: "object", required: ["say"], properties: { say: { type: "string", minLength: 1, maxLength: 400 } } };

const MAX_INPUT = 500;
const MAX_MEMORIES = 64;
const MAX_HISTORY = 40;
const MAX_OPTION = 2147483647;
const NOTHING = "- nothing";

interface Resolved {
  memoryTokens: number;
  memoryMax: number;
  historyTurns: number;
  maxRepairs: number;
}

/** Defaults for absent (`undefined`) options; anything else must be an integer in `0..2^31-1`, else `RangeError`. */
export function resolveOptions(options: TurnOptions = {}): Resolved {
  const pick = (key: keyof TurnOptions, fallback: number): number => {
    const v: unknown = options[key];
    if (v === undefined) return fallback;
    if (typeof v !== "number" || !Number.isInteger(v) || v < 0 || v > MAX_OPTION) throw new RangeError(`${key} must be an integer from 0 to ${MAX_OPTION}, got ${String(v)}`);
    return v;
  };
  return { memoryTokens: pick("memoryTokens", 120), memoryMax: pick("memoryMax", 5), historyTurns: pick("historyTurns", 4), maxRepairs: pick("maxRepairs", 1) };
}

/** The state before the first turn. */
export function initialState(spec: NpcSpec): NpcState {
  return { turn: 0, disposition: spec.disposition.start, flags: [], items: [], memories: [], history: [], used: [], usedReactions: [] };
}

/** A mutable working copy of the parts of the state that rules change. */
interface Work {
  disposition: number;
  flags: string[];
  items: string[];
  memories: Memory[];
}

function holds(c: Condition | undefined, s: { disposition: number; flags: readonly string[]; items: readonly string[] }): boolean {
  if (c === undefined) return true;
  if (c.minDisposition !== undefined && s.disposition < c.minDisposition) return false;
  if (c.maxDisposition !== undefined && s.disposition > c.maxDisposition) return false;
  if (c.flags !== undefined && !c.flags.every((f) => s.flags.includes(f))) return false;
  if (c.missingFlags !== undefined && c.missingFlags.some((f) => s.flags.includes(f))) return false;
  if (c.items !== undefined && !c.items.every((i) => s.items.includes(i))) return false;
  if (c.missingItems !== undefined && c.missingItems.some((i) => s.items.includes(i))) return false;
  return true;
}

const addAll = (list: string[], names: readonly string[] | undefined): string[] => {
  const out = [...list];
  for (const n of names ?? []) if (!out.includes(n)) out.push(n);
  return out;
};
const removeAll = (list: string[], names: readonly string[] | undefined): string[] => (names === undefined ? list : list.filter((n) => !names.includes(n)));

/** One effect: delta then clamp, additions, then removals. Returns a new work copy. */
function apply(w: Work, e: Effects | undefined, spec: NpcSpec): Work {
  if (e === undefined) return w;
  const raw = w.disposition + (e.disposition ?? 0);
  const disposition = Math.min(spec.disposition.max, Math.max(spec.disposition.min, raw));
  const flags = removeAll(addAll(w.flags, e.addFlags), e.removeFlags);
  const items = removeAll(addAll(w.items, e.addItems), e.removeItems);
  return { ...w, disposition, flags, items };
}

function remember(w: Work, turn: number, m: { text: string; importance: number } | undefined): Work {
  if (m === undefined) return w;
  return { ...w, memories: [...w.memories, { turn, text: m.text, importance: m.importance }] };
}

const newest = <T>(list: readonly T[], n: number): T[] => list.slice(Math.max(0, list.length - n));

/** Memory selection over the memories that existed before the turn; kept ones in their original order. */
function selectMemories(memories: readonly Memory[], inputTokens: readonly string[], o: Resolved): Memory[] {
  const wanted = new Set(inputTokens);
  const ranked = memories.map((m, position) => {
    const present = new Set(tokenize(m.text));
    let overlap = 0;
    for (const t of wanted) if (present.has(t)) overlap++;
    return { m, position, overlap };
  });
  ranked.sort((a, b) => b.overlap - a.overlap || b.m.importance - a.m.importance || b.m.turn - a.m.turn || b.position - a.position);
  const kept: typeof ranked = [];
  let tokens = 0;
  for (const r of ranked) {
    const cost = estimateTokens(r.m.text);
    if (kept.length + 1 <= o.memoryMax && tokens + cost <= o.memoryTokens) {
      kept.push(r);
      tokens += cost;
    }
  }
  return kept.sort((a, b) => a.position - b.position).map((r) => r.m);
}

function buildPrompt(spec: NpcSpec, disposition: number, facts: readonly string[], memories: readonly string[], actions: readonly Action[]): string {
  const section = (lines: string[]): string[] => (lines.length === 0 ? [NOTHING] : lines);
  return [
    `You are ${spec.name}. ${spec.persona}`,
    PROMPT_REPLY_LINE,
    `Disposition toward the player: ${disposition} (from ${spec.disposition.min} to ${spec.disposition.max}).`,
    "Facts you know:",
    ...section(facts.map((f) => `- ${f}`)),
    "Things you remember:",
    ...section(memories.map((m) => `- ${m}`)),
    "Actions you may take:",
    ...section(actions.map((a) => `- ${a.id}: ${a.description}`)),
  ].join("\n");
}

/** Trims JSON whitespace and checks 1..500 code points; else `NpcError(invalid_input)`. */
function checkInput(input: unknown): string {
  if (typeof input !== "string") throw new NpcError("invalid_input", "input is not a string");
  const trimmed = trimJson(input);
  const n = codePointsUpTo(trimmed, MAX_INPUT);
  if (n < 1 || n > MAX_INPUT) throw new NpcError("invalid_input", `input must be 1 to ${MAX_INPUT} code points after trimming`);
  return trimmed;
}

type Outcome =
  | { kind: "fallback"; reason: "invalid_output" }
  | { kind: "fallback"; reason: "provider_error"; errorKind: ErrorKind }
  | { kind: "reply"; say: string; value: Record<string, unknown> };

async function askModel(provider: Provider, messages: Message[], maxRepairs: number): Promise<{ outcome: Outcome; attempts: number }> {
  let attempts = 0;
  // What the provider itself threw: a `StructuredError` of its own is not the repair loop's verdict and propagates.
  let thrown: unknown;
  const counted: Provider = {
    id: provider.id,
    async complete(request) {
      attempts++;
      try {
        return await provider.complete(request);
      } catch (e) {
        thrown = e;
        throw e;
      }
    },
  };
  try {
    const r = await structured(counted, { messages }, SAY_SCHEMA, { maxRepairs });
    const value = r.value as Record<string, unknown>;
    const say = trimJson(value["say"] as string);
    if (say.length === 0) return { outcome: { kind: "fallback", reason: "invalid_output" }, attempts };
    return { outcome: { kind: "reply", say, value }, attempts };
  } catch (e) {
    if (e === thrown && !(e instanceof ProviderError)) throw e;
    if (e instanceof StructuredError) return { outcome: { kind: "fallback", reason: "invalid_output" }, attempts };
    if (e instanceof ProviderError) return { outcome: { kind: "fallback", reason: "provider_error", errorKind: e.kind }, attempts };
    throw e;
  }
}

/**
 * Plays one turn. See contracts/npc/README.md for every rule. Never mutates its arguments. Assumes a spec returned by
 * `validateSpec` (a hand-built one may break the rules, for example with no fallback line).
 */
export async function takeTurn(spec: NpcSpec, state: NpcState, input: string, provider: Provider, options?: TurnOptions): Promise<TurnResult> {
  return turnWith(spec, state, input, provider, resolveOptions(options));
}

/** `takeTurn` with already resolved options (used by `runScenario`). */
export async function turnWith(spec: NpcSpec, given: NpcState, input: string, provider: Provider, o: Resolved): Promise<TurnResult> {
  const said = checkInput(input);
  // A snapshot of the state's lists, so a caller or provider that changes them during the model call changes nothing.
  const state: NpcState = {
    ...given,
    flags: [...given.flags],
    items: [...given.items],
    memories: [...given.memories],
    history: [...given.history],
    used: [...given.used],
    usedReactions: [...given.usedReactions],
  };
  const turn = state.turn + 1;
  const inputTokens = tokenize(said);

  // 2. Reactions: decided on the state before the turn, applied in spec order.
  const fired = spec.reactions.filter(
    (r) => anyPhraseMatches(r.phrases, inputTokens) && holds(r.when, state) && !(r.once === true && state.usedReactions.includes(r.id)),
  );
  let work: Work = { disposition: state.disposition, flags: [...state.flags], items: [...state.items], memories: [...state.memories] };
  const usedReactions = [...state.usedReactions];
  for (const r of fired) {
    work = remember(apply(work, r.effects, spec), turn, r.memory);
    if (r.once === true && !usedReactions.includes(r.id)) usedReactions.push(r.id);
  }

  // 3. Knowledge and actions, on the state after the reactions.
  const facts = spec.facts.filter((f) => holds(f.when, work)).map((f) => f.text);
  const available = spec.actions.filter((a) => holds(a.when, work) && !(a.once === true && state.used.includes(a.id)));

  // 4-5. Memories and prompt.
  const memories = selectMemories(state.memories, inputTokens, o).map((m) => m.text);
  const prompt = buildPrompt(spec, work.disposition, facts, memories, available);
  const historyCount = Math.min(state.history.length, o.historyTurns * 2);
  const messages: Message[] = [
    { role: "system", content: prompt },
    ...newest(state.history, historyCount).map((m) => ({ role: m.role, content: m.content })),
    { role: "user", content: said },
  ];

  // 6. Model.
  const { outcome, attempts } = await askModel(provider, messages, o.maxRepairs);
  const fallbackLine = spec.fallbacks[(turn - 1) % spec.fallbacks.length]!;

  let say = fallbackLine;
  let applied: string | null = null;
  let requested: string | null = null;
  let source: TurnResult["source"] = "fallback";
  let reason: TurnReason | undefined;
  let errorKind: ErrorKind | undefined;
  let guardId: string | undefined;
  let used = [...state.used];

  if (outcome.kind === "fallback") {
    reason = outcome.reason;
    if (outcome.reason === "provider_error") errorKind = outcome.errorKind;
  } else {
    // 7. Action.
    const value = outcome.value;
    const proposed: unknown = Object.hasOwn(value, "action") ? value["action"] : undefined;
    const none = proposed === undefined || proposed === null || proposed === "" || proposed === "none";
    const action = none || typeof proposed !== "string" ? undefined : spec.actions.find((a) => a.id === proposed);
    if (!none && action === undefined) {
      source = "rules";
      reason = "unknown_action";
    } else if (action !== undefined && !available.includes(action)) {
      source = "rules";
      reason = "not_allowed";
      requested = action.id;
      say = action.refusal ?? fallbackLine;
    } else {
      // 8. Guards, on a copy with the accepted action's effects.
      requested = action?.id ?? null;
      const copy = apply(work, action?.effects, spec);
      // A phrase blocks when it matches as written OR with both sides stripped of the guard-ignored code points.
      const sayText = guardText(outcome.say);
      const guard = spec.guards.find((g) => g.phrases.some((p) => guardPhraseMatches(p, sayText)) && !holds(g.unless, copy));
      if (guard !== undefined) {
        source = "rules";
        reason = "guarded";
        guardId = guard.id;
      } else {
        // 9. The model's turn stands.
        source = "model";
        say = outcome.say;
        work = copy;
        if (action !== undefined) {
          applied = action.id;
          if (!used.includes(action.id)) used = [...used, action.id];
          work = remember(work, turn, action.memory);
        }
      }
    }
  }

  // 10. New state.
  const next: NpcState = {
    turn,
    disposition: work.disposition,
    flags: work.flags,
    items: work.items,
    memories: newest(work.memories, MAX_MEMORIES),
    history: newest([...state.history, { role: "user", content: said }, { role: "assistant", content: say }], MAX_HISTORY),
    used,
    usedReactions,
  };
  return {
    say,
    action: applied,
    requestedAction: requested,
    source,
    ...(reason === undefined ? {} : { reason }),
    ...(errorKind === undefined ? {} : { errorKind }),
    ...(guardId === undefined ? {} : { guardId }),
    reactions: fired.map((r) => r.id),
    attempts,
    prompt,
    state: next,
  };
}
