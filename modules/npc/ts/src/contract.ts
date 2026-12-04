import { MockProvider, type CompletionRequest, type Message, type Provider, type ScriptEntry } from "@ilabs/providers";
import { NpcError } from "./errors.js";
import { phraseMatches } from "./match.js";
import { runScenario } from "./scenario.js";
import { validateSpec } from "./spec.js";
import { initialState, takeTurn } from "./turn.js";
import type { NpcState, TurnOptions, TurnResult } from "./types.js";

/** A parsed `contracts/npc/*.json` file (checked by `runFixture` itself, so it may be malformed). */
export interface Fixture {
  name: string;
  setup: { kind: string } & Record<string, unknown>;
  expect: Record<string, unknown>;
}

export interface FixtureRun {
  /** The actual outcome, in the shape of `expect`: compare it with exact deep equality. */
  actual: Record<string, unknown>;
  /** Every request the mock provider received, in order (empty for `spec` and `match`). */
  requests: CompletionRequest[];
}

type Obj = Record<string, unknown>;

function invalid(reason: string): never {
  throw new Error(`invalid fixture: ${reason}`);
}

const isObj = (v: unknown): v is Obj => typeof v === "object" && v !== null && !Array.isArray(v);

/** Rejects unknown keys, then missing required keys, of a raw JSON object. */
function shape(o: Obj, required: readonly string[], optional: readonly string[]): void {
  for (const k of Object.keys(o)) if (!required.includes(k) && !optional.includes(k)) invalid(`unknown key: ${k}`);
  for (const k of required) if (!Object.hasOwn(o, k)) invalid(`missing key: ${k}`);
}
function object(v: unknown, key: string): Obj {
  if (!isObj(v)) invalid(`wrong type: ${key}`);
  return v;
}
function array(v: unknown, key: string): unknown[] {
  if (!Array.isArray(v)) invalid(`wrong type: ${key}`);
  return v;
}
function str(v: unknown, key: string): string {
  if (typeof v !== "string") invalid(`wrong type: ${key}`);
  return v;
}
function int(v: unknown, key: string): number {
  if (typeof v !== "number" || !Number.isInteger(v)) invalid(`wrong type: ${key}`);
  return v;
}
function nonNegative(v: unknown, key: string): number {
  const n = int(v, key);
  if (n < 0) invalid(`wrong type: ${key}`);
  return n;
}
const strings = (v: unknown, key: string): string[] => array(v, key).map((s) => str(s, key));

interface KindSpec {
  required: string[];
  optional: string[];
  expect: string[];
  /** Kinds whose error expectation also carries `calls`. */
  calls: boolean;
}

const KINDS: ReadonlyMap<string, KindSpec> = new Map<string, KindSpec>([
  ["spec", { required: ["spec"], optional: [], expect: ["valid"], calls: false }],
  ["match", { required: ["phrase", "text"], optional: [], expect: ["matches"], calls: false }],
  ["turn", { required: ["spec", "input", "provider"], optional: ["state", "options"], expect: ["result", "request"], calls: true }],
  ["scenario", { required: ["spec", "inputs", "provider"], optional: ["options"], expect: ["turns", "summary", "state"], calls: true }],
]);

const PROVIDER_ID = "mock";
const PROVIDER_ERROR_KINDS: readonly string[] = ["rate_limit", "timeout", "invalid_output", "unavailable"];
const ROLES: readonly string[] = ["system", "user", "assistant"];
const ERROR_KINDS: readonly string[] = ["invalid_spec", "invalid_input"];
const OPTION_KEYS = ["memoryTokens", "memoryMax", "historyTurns", "maxRepairs"] as const;

function parseScript(v: unknown): ScriptEntry[] {
  const p = object(v, "provider");
  shape(p, ["script"], []);
  return array(p["script"], "script").map((raw, i) => {
    const entry = object(raw, "script");
    if (!Object.hasOwn(entry, "response") && !Object.hasOwn(entry, "error")) invalid(`script entry ${i + 1} of provider ${PROVIDER_ID} has neither response nor error`);
    shape(entry, [], ["response", "error"]);
    if (Object.hasOwn(entry, "response")) str(entry["response"], "response");
    if (Object.hasOwn(entry, "error")) {
      const err = object(entry["error"], "error");
      shape(err, ["kind"], ["retryAfterMs"]);
      const kind = str(err["kind"], "kind");
      if (!PROVIDER_ERROR_KINDS.includes(kind)) invalid(`unknown provider error kind: ${kind}`);
      if (Object.hasOwn(err, "retryAfterMs")) int(err["retryAfterMs"], "retryAfterMs");
    }
    return entry as unknown as ScriptEntry;
  });
}

function parseOptions(v: unknown): TurnOptions {
  const o = object(v, "options");
  shape(o, [], OPTION_KEYS);
  const out: TurnOptions = {};
  for (const k of OPTION_KEYS) if (Object.hasOwn(o, k)) out[k] = int(o[k], k);
  return out;
}

/** The harness builds a trusted state from JSON (the library has no state parser). */
function parseState(v: unknown): NpcState {
  const o = object(v, "state");
  shape(o, ["turn", "disposition", "flags", "items", "memories", "history", "used", "usedReactions"], []);
  const memories = array(o["memories"], "memories").map((raw) => {
    const m = object(raw, "memories");
    shape(m, ["turn", "text", "importance"], []);
    return { turn: int(m["turn"], "turn"), text: str(m["text"], "text"), importance: int(m["importance"], "importance") };
  });
  const history = array(o["history"], "history").map((raw): Message => {
    const m = object(raw, "history");
    shape(m, ["role", "content"], []);
    const role = str(m["role"], "role");
    if (!ROLES.includes(role)) invalid("wrong type: role");
    return { role: role as Message["role"], content: str(m["content"], "content") };
  });
  return {
    turn: nonNegative(o["turn"], "turn"),
    disposition: int(o["disposition"], "disposition"),
    flags: strings(o["flags"], "flags"),
    items: strings(o["items"], "items"),
    memories,
    history,
    used: strings(o["used"], "used"),
    usedReactions: strings(o["usedReactions"], "usedReactions"),
  };
}

function checkExpect(kind: KindSpec, raw: unknown): void {
  const exp = object(raw, "expect");
  if (Object.hasOwn(exp, "error")) {
    shape(exp, kind.calls ? ["error", "calls"] : ["error"], []);
    shape(object(exp["error"], "error"), ["kind"], []);
    if (!ERROR_KINDS.includes(str((exp["error"] as Obj)["kind"], "kind"))) invalid("wrong type: kind");
    if (kind.calls) int(exp["calls"], "calls");
    return;
  }
  if (kind.expect.some((k) => !Object.hasOwn(exp, k))) invalid("expect has neither the keys of its kind nor error");
  shape(exp, kind.expect, []);
}

/** A turn result without `prompt` and `state`: one entry of a scenario's `turns`. */
function digest(r: TurnResult): Obj {
  const { prompt: _prompt, state: _state, ...rest } = r;
  return rest;
}

/** Runs a contract fixture. Browser-safe. Malformed fixtures fail with `invalid fixture: <reason>`. */
export async function runFixture(fixture: Fixture): Promise<FixtureRun> {
  const fx = object(fixture as unknown, "fixture");
  shape(fx, ["name", "setup", "expect"], []);
  str(fx["name"], "name");
  const setup = object(fx["setup"], "setup");
  if (!Object.hasOwn(setup, "kind")) invalid("missing key: kind");
  const kindName = str(setup["kind"], "kind");
  const kind = KINDS.get(kindName);
  if (kind === undefined) invalid(`unknown setup kind: ${kindName}`);
  shape(setup, ["kind", ...kind.required], kind.optional);

  // Validate the whole setup before the expectation.
  const phrase = kindName === "match" ? str(setup["phrase"], "phrase") : "";
  const text = kindName === "match" ? str(setup["text"], "text") : "";
  const input = kindName === "turn" ? str(setup["input"], "input") : "";
  const inputs = kindName === "scenario" ? strings(setup["inputs"], "inputs") : [];
  const script = Object.hasOwn(setup, "provider") ? parseScript(setup["provider"]) : [];
  const state = Object.hasOwn(setup, "state") ? parseState(setup["state"]) : undefined;
  const options = Object.hasOwn(setup, "options") ? parseOptions(setup["options"]) : undefined;
  checkExpect(kind, fx["expect"]);

  const requests: CompletionRequest[] = [];
  const mock = new MockProvider(PROVIDER_ID, script);
  const provider: Provider = {
    id: PROVIDER_ID,
    complete(request) {
      requests.push(structuredClone(request));
      return mock.complete(request);
    },
  };
  const finish = (actual: Obj): FixtureRun => ({ actual, requests });

  try {
    switch (kindName) {
      case "spec":
        validateSpec(setup["spec"]);
        return finish({ valid: true });
      case "match":
        return finish({ matches: phraseMatches(phrase, text) });
      case "turn": {
        const spec = validateSpec(setup["spec"]);
        const r = await takeTurn(spec, state ?? initialState(spec), input, provider, options);
        return finish({ result: r, request: requests[0]?.messages });
      }
      default: {
        const spec = validateSpec(setup["spec"]);
        const r = await runScenario(spec, inputs, provider, options);
        const last = r.turns.length === 0 ? initialState(spec) : r.turns[r.turns.length - 1]!.state;
        return finish({ turns: r.turns.map(digest), summary: r.summary, state: last });
      }
    }
  } catch (e) {
    if (e instanceof NpcError) return finish(kind.calls ? { error: { kind: e.kind }, calls: requests.length } : { error: { kind: e.kind } });
    throw e;
  }
}
