import { tokenize } from "@ilabs/rag";
import { NpcError } from "./errors.js";
import { guardPhraseMatches, guardText } from "./match.js";
import { codePointsUpTo, isBlank, isIdName, stripGuardIgnored } from "./text.js";
import type { Action, Condition, Effects, Fact, Guard, MemorySpec, NpcSpec, Reaction } from "./types.js";

type Obj = Record<string, unknown>;

/** Caps of the contract. */
const MAX_LIST = 32;
const MAX_PHRASES = 16;
const MAX_PHRASE = 80;
const MAX_FALLBACKS = 8;
const MAX_NAME = 80;
const MAX_PERSONA = 600;
const MAX_TEXT = 400;
const LIMIT = 100;

function fail(detail: string): never {
  throw new NpcError("invalid_spec", detail);
}

/** A plain JSON object (not an array, not null, no foreign prototype). */
function obj(v: unknown, where: string): Obj {
  if (typeof v !== "object" || v === null || Array.isArray(v)) fail(`${where} is not an object`);
  const proto: unknown = Object.getPrototypeOf(v);
  if (proto !== Object.prototype && proto !== null) fail(`${where} is not a plain object`);
  return v as Obj;
}

/** Unknown keys, missing required keys and `null` values are all invalid. Returns the present optional keys. */
function keys(o: Obj, required: readonly string[], optional: readonly string[], where: string): void {
  for (const k of Object.keys(o)) {
    if (!required.includes(k) && !optional.includes(k)) fail(`unknown key ${where}.${k}`);
    if (o[k] === null) fail(`${where}.${k} is null`);
  }
  for (const k of required) if (!Object.hasOwn(o, k)) fail(`missing key ${where}.${k}`);
}

const has = (o: Obj, k: string): boolean => Object.hasOwn(o, k);

/** An integral JSON number in `[lo, hi]`; `-0` becomes `0`. */
function int(v: unknown, lo: number, hi: number, where: string): number {
  if (typeof v !== "number" || !Number.isInteger(v)) fail(`${where} is not an integer`);
  if (v < lo || v > hi) fail(`${where} is out of range`);
  return v === 0 ? 0 : v;
}

function bool(v: unknown, where: string): boolean {
  if (typeof v !== "boolean") fail(`${where} is not a boolean`);
  return v;
}

/** A non-blank string of at most `max` code points (measured on the string as given). */
function text(v: unknown, max: number, where: string): string {
  if (typeof v !== "string") fail(`${where} is not a string`);
  if (isBlank(v)) fail(`${where} is empty`);
  if (codePointsUpTo(v, max) > max) fail(`${where} is longer than ${max}`);
  return v;
}

function idName(v: unknown, where: string): string {
  if (typeof v !== "string" || !isIdName(v)) fail(`${where} is not a valid id`);
  return v;
}

function list(v: unknown, max: number, where: string): unknown[] {
  if (!Array.isArray(v)) fail(`${where} is not an array`);
  if (v.length > max) fail(`${where} has more than ${max} entries`);
  return v;
}

/** A list of distinct names. */
function names(v: unknown, where: string): string[] {
  const out = list(v, MAX_LIST, where).map((n, i) => idName(n, `${where}[${i}]`));
  if (new Set(out).size !== out.length) fail(`${where} has a duplicate`);
  return out;
}

function uniqueIds(items: ReadonlyArray<{ id: string }>, where: string): void {
  const seen = new Set<string>();
  for (const it of items) {
    if (seen.has(it.id)) fail(`duplicate id ${it.id} in ${where}`);
    seen.add(it.id);
  }
}

function condition(v: unknown, where: string): Condition {
  const o = obj(v, where);
  keys(o, [], ["minDisposition", "maxDisposition", "flags", "missingFlags", "items", "missingItems"], where);
  const c: Condition = {};
  if (has(o, "minDisposition")) c.minDisposition = int(o["minDisposition"], -LIMIT, LIMIT, `${where}.minDisposition`);
  if (has(o, "maxDisposition")) c.maxDisposition = int(o["maxDisposition"], -LIMIT, LIMIT, `${where}.maxDisposition`);
  if (has(o, "flags")) c.flags = names(o["flags"], `${where}.flags`);
  if (has(o, "missingFlags")) c.missingFlags = names(o["missingFlags"], `${where}.missingFlags`);
  if (has(o, "items")) c.items = names(o["items"], `${where}.items`);
  if (has(o, "missingItems")) c.missingItems = names(o["missingItems"], `${where}.missingItems`);
  return c;
}

function effects(v: unknown, where: string): Effects {
  const o = obj(v, where);
  keys(o, [], ["disposition", "addFlags", "removeFlags", "addItems", "removeItems"], where);
  const e: Effects = {};
  if (has(o, "disposition")) e.disposition = int(o["disposition"], -LIMIT, LIMIT, `${where}.disposition`);
  if (has(o, "addFlags")) e.addFlags = names(o["addFlags"], `${where}.addFlags`);
  if (has(o, "removeFlags")) e.removeFlags = names(o["removeFlags"], `${where}.removeFlags`);
  if (has(o, "addItems")) e.addItems = names(o["addItems"], `${where}.addItems`);
  if (has(o, "removeItems")) e.removeItems = names(o["removeItems"], `${where}.removeItems`);
  return e;
}

function memory(v: unknown, where: string): MemorySpec {
  const o = obj(v, where);
  keys(o, ["text", "importance"], [], where);
  return { text: text(o["text"], MAX_TEXT, `${where}.text`), importance: int(o["importance"], 1, 5, `${where}.importance`) };
}

/** Reaction and guard phrases; a guard phrase must also keep a token once the guard-ignored code points are removed. */
function phrases(v: unknown, where: string, guard: boolean): string[] {
  const out = list(v, MAX_PHRASES, where).map((p, i) => {
    if (typeof p !== "string") fail(`${where}[${i}] is not a string`);
    if (codePointsUpTo(p, MAX_PHRASE) > MAX_PHRASE) fail(`${where}[${i}] is longer than ${MAX_PHRASE}`);
    if (tokenize(p).length === 0) fail(`${where}[${i}] has no token`);
    if (guard && tokenize(stripGuardIgnored(p)).length === 0) fail(`${where}[${i}] has no token without the guard-ignored code points`);
    return p;
  });
  if (out.length === 0) fail(`${where} is empty`);
  return out;
}

function fact(v: unknown, where: string): Fact {
  const o = obj(v, where);
  keys(o, ["id", "text"], ["when"], where);
  const f: Fact = { id: idName(o["id"], `${where}.id`), text: text(o["text"], MAX_TEXT, `${where}.text`) };
  if (has(o, "when")) f.when = condition(o["when"], `${where}.when`);
  return f;
}

function action(v: unknown, where: string): Action {
  const o = obj(v, where);
  keys(o, ["id", "description"], ["when", "effects", "once", "refusal", "memory"], where);
  const id = idName(o["id"], `${where}.id`);
  if (id === "none") fail(`${where}.id is none`);
  const a: Action = { id, description: text(o["description"], MAX_TEXT, `${where}.description`) };
  if (has(o, "when")) a.when = condition(o["when"], `${where}.when`);
  if (has(o, "effects")) a.effects = effects(o["effects"], `${where}.effects`);
  if (has(o, "once")) a.once = bool(o["once"], `${where}.once`);
  if (has(o, "refusal")) a.refusal = text(o["refusal"], MAX_TEXT, `${where}.refusal`);
  if (has(o, "memory")) a.memory = memory(o["memory"], `${where}.memory`);
  return a;
}

function reaction(v: unknown, where: string): Reaction {
  const o = obj(v, where);
  keys(o, ["id", "phrases"], ["when", "once", "effects", "memory"], where);
  const r: Reaction = { id: idName(o["id"], `${where}.id`), phrases: phrases(o["phrases"], `${where}.phrases`, false) };
  if (has(o, "when")) r.when = condition(o["when"], `${where}.when`);
  if (has(o, "once")) r.once = bool(o["once"], `${where}.once`);
  if (has(o, "effects")) r.effects = effects(o["effects"], `${where}.effects`);
  if (has(o, "memory")) r.memory = memory(o["memory"], `${where}.memory`);
  return r;
}

function guard(v: unknown, where: string): Guard {
  const o = obj(v, where);
  keys(o, ["id", "phrases", "unless"], [], where);
  return { id: idName(o["id"], `${where}.id`), phrases: phrases(o["phrases"], `${where}.phrases`, true), unless: condition(o["unless"], `${where}.unless`) };
}

function entries<T>(v: unknown, where: string, parse: (e: unknown, where: string) => T): T[] {
  return list(v, MAX_LIST, where).map((e, i) => parse(e, `${where}[${i}]`));
}

/**
 * Validates a parsed JSON value and returns the typed spec: a fresh copy with the same keys (integral numbers as
 * integers, `-0` as `0`). Throws `NpcError(invalid_spec)` on the first violation found (which one is not pinned).
 */
export function validateSpec(value: unknown): NpcSpec {
  const o = obj(value, "spec");
  keys(o, ["id", "name", "persona", "disposition", "facts", "actions", "reactions", "guards", "fallbacks"], ["goalFlag"], "spec");
  const d = obj(o["disposition"], "disposition");
  keys(d, ["start", "min", "max"], [], "disposition");
  const disposition = {
    start: int(d["start"], -LIMIT, LIMIT, "disposition.start"),
    min: int(d["min"], -LIMIT, LIMIT, "disposition.min"),
    max: int(d["max"], -LIMIT, LIMIT, "disposition.max"),
  };
  if (!(disposition.min <= disposition.start && disposition.start <= disposition.max)) fail("disposition is not min <= start <= max");

  const facts = entries(o["facts"], "facts", fact);
  const actions = entries(o["actions"], "actions", action);
  const reactions = entries(o["reactions"], "reactions", reaction);
  const guards = entries(o["guards"], "guards", guard);
  uniqueIds(facts, "facts");
  uniqueIds(actions, "actions");
  uniqueIds(reactions, "reactions");
  uniqueIds(guards, "guards");

  const fallbacks = list(o["fallbacks"], MAX_FALLBACKS, "fallbacks").map((f, i) => text(f, MAX_TEXT, `fallbacks[${i}]`));
  if (fallbacks.length === 0) fail("fallbacks is empty");

  // A line the rules may show instead of the model's must never trip a guard, with the guard matching of `takeTurn`
  // step 8 (the phrase matches the line in any of the four forms: as written, or both stripped the same way).
  const guardPhrases = guards.flatMap((g) => g.phrases);
  const lines = [...fallbacks, ...actions.flatMap((a) => (a.refusal === undefined ? [] : [a.refusal]))];
  for (const line of lines) {
    const lineText = guardText(line);
    if (guardPhrases.some((p) => guardPhraseMatches(p, lineText))) fail(`a fallback or refusal line matches a guard phrase`);
  }

  const spec: NpcSpec = {
    id: idName(o["id"], "id"),
    name: text(o["name"], MAX_NAME, "name"),
    persona: text(o["persona"], MAX_PERSONA, "persona"),
    disposition,
    facts,
    actions,
    reactions,
    guards,
    fallbacks,
  };
  if (has(o, "goalFlag")) spec.goalFlag = idName(o["goalFlag"], "goalFlag");
  // Same key order as the input shape, so a validated spec round-trips through `validateSpec`.
  return {
    id: spec.id,
    name: spec.name,
    persona: spec.persona,
    ...(spec.goalFlag === undefined ? {} : { goalFlag: spec.goalFlag }),
    disposition,
    facts,
    actions,
    reactions,
    guards,
    fallbacks,
  };
}
