import { phraseMatches } from "@ilabs/npc";
import type { CompletionRequest, CompletionResponse, Message, Provider } from "@ilabs/providers";

/**
 * One rule of the scripted demo model (demos/npc-scene/README.md is the normative description; the Android twin
 * follows it to the letter). Every present condition must hold; a rule with no condition always holds.
 */
export interface ScriptedRule {
  id: string;
  /** Holds when some phrase matches the player's message (`phraseMatches`). */
  input?: string[];
  /** Holds when the system message has a line that starts with `- {offers}: ` (the action is available). */
  offers?: string;
  /** Holds when the phrase matches the whole system message (a fact that is visible). */
  knows?: string;
  /** The reply text, sent verbatim. */
  reply: string;
}

export interface ScriptedModel {
  /** Every call whose 1-based number is a multiple of this answers `broken` instead (0: never). */
  brokenEvery: number;
  /** A reply that is not valid JSON. */
  broken: string;
  /** First rule that holds wins; the last rule has no condition. */
  rules: ScriptedRule[];
}

const RULE_KEYS = new Set(["id", "input", "offers", "knows", "reply"]);
const MODEL_KEYS = new Set(["brokenEvery", "broken", "rules"]);

function fail(detail: string): never {
  throw new Error(`invalid scripted model: ${detail}`);
}

const isObject = (v: unknown): v is Record<string, unknown> => typeof v === "object" && v !== null && !Array.isArray(v);

/** Checks the shape of a scripted model file and returns a fresh copy. Throws `invalid scripted model: …`. */
export function parseScripted(value: unknown): ScriptedModel {
  if (!isObject(value)) fail("not an object");
  for (const k of Object.keys(value)) if (!MODEL_KEYS.has(k)) fail(`unknown key ${k}`);
  const { brokenEvery, broken, rules } = value;
  if (typeof brokenEvery !== "number" || !Number.isInteger(brokenEvery) || brokenEvery < 0) fail("brokenEvery");
  if (typeof broken !== "string") fail("broken");
  if (!Array.isArray(rules) || rules.length === 0) fail("rules");
  const ids = new Set<string>();
  const out: ScriptedRule[] = rules.map((r, i) => {
    if (!isObject(r)) fail(`rule ${i + 1}`);
    for (const k of Object.keys(r)) if (!RULE_KEYS.has(k)) fail(`rule ${i + 1}: unknown key ${k}`);
    if (typeof r.id !== "string" || r.id === "" || ids.has(r.id)) fail(`rule ${i + 1}: id`);
    ids.add(r.id);
    if (typeof r.reply !== "string") fail(`rule ${r.id}: reply`);
    const rule: ScriptedRule = { id: r.id, reply: r.reply };
    if (r.input !== undefined) {
      if (!Array.isArray(r.input) || r.input.length === 0 || !r.input.every((p) => typeof p === "string")) fail(`rule ${r.id}: input`);
      rule.input = [...(r.input as string[])];
    }
    if (r.offers !== undefined) {
      if (typeof r.offers !== "string" || r.offers === "") fail(`rule ${r.id}: offers`);
      rule.offers = r.offers;
    }
    if (r.knows !== undefined) {
      if (typeof r.knows !== "string" || r.knows === "") fail(`rule ${r.id}: knows`);
      rule.knows = r.knows;
    }
    return rule;
  });
  const last = out[out.length - 1]!;
  if (last.input !== undefined || last.offers !== undefined || last.knows !== undefined) fail("the last rule must have no condition");
  return { brokenEvery, broken, rules: out };
}

/** True when `text` is a reply this model can produce that is never shown (raw JSON or prose), so it marks a repair. */
function isOwnReply(model: ScriptedModel, text: string): boolean {
  return text === model.broken || model.rules.some((r) => r.reply === text);
}

/**
 * The player's message of a request. A repair request of `structured` ends with (assistant: the bad reply, user:
 * the repair instruction); it is recognised by the assistant message being one of this model's own replies, and the
 * player's message is then the one before it. Otherwise it is the last message.
 */
export function playerMessage(model: ScriptedModel, messages: readonly Message[]): string {
  const n = messages.length;
  if (n >= 3 && messages[n - 2]!.role === "assistant" && isOwnReply(model, messages[n - 2]!.content) && messages[n - 3]!.role === "user") {
    return messages[n - 3]!.content;
  }
  return n > 0 ? messages[n - 1]!.content : "";
}

/** True when the system text offers the action: some line starts with `- {id}: `. */
function offersAction(system: string, id: string): boolean {
  const prefix = `- ${id}: `;
  return system.split("\n").some((line) => line.startsWith(prefix));
}

/** The reply of call number `call` (1-based) to `messages`. Pure. */
export function scriptedReply(model: ScriptedModel, messages: readonly Message[], call: number): string {
  if (model.brokenEvery > 0 && call % model.brokenEvery === 0) return model.broken;
  const system = messages.length > 0 && messages[0]!.role === "system" ? messages[0]!.content : "";
  const said = playerMessage(model, messages);
  for (const rule of model.rules) {
    if (rule.input !== undefined && !rule.input.some((p) => phraseMatches(p, said))) continue;
    if (rule.offers !== undefined && !offersAction(system, rule.offers)) continue;
    if (rule.knows !== undefined && !phraseMatches(rule.knows, system)) continue;
    return rule.reply;
  }
  return model.rules[model.rules.length - 1]!.reply;
}

/** The scripted demo model as a `Provider`. It counts its calls, so one instance belongs to one game. Never fails. */
export class ScriptedProvider implements Provider {
  readonly id = "scripted";
  private count = 0;
  private readonly model: ScriptedModel;

  constructor(model: ScriptedModel) {
    this.model = model;
  }

  /** Calls made so far. */
  get calls(): number {
    return this.count;
  }

  async complete(req: CompletionRequest): Promise<CompletionResponse> {
    this.count++;
    return { text: scriptedReply(this.model, req.messages, this.count), provider: this.id };
  }
}
