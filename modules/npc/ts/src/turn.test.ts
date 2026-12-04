import { MockProvider, ProviderError, type CompletionRequest, type Provider, type ScriptEntry } from "@ilabs/providers";
import { StructuredError } from "@ilabs/structured";
import { describe, expect, it } from "vitest";
import { NpcError } from "./errors.js";
import { runScenario } from "./scenario.js";
import { validateSpec } from "./spec.js";
import { initialState, takeTurn } from "./turn.js";
import type { NpcSpec, NpcState } from "./types.js";

const SPEC: NpcSpec = validateSpec({
  id: "keeper",
  name: "Mara",
  persona: "Keeper of the old archive.",
  goalFlag: "has_key",
  disposition: { start: 0, min: -50, max: 50 },
  facts: [
    { id: "archive", text: "The archive opens at dawn." },
    { id: "password", text: "The password is swordfish.", when: { minDisposition: 30 } },
  ],
  actions: [
    { id: "give_key", description: "Hand over the key.", when: { minDisposition: 20 }, effects: { addItems: ["key"], addFlags: ["has_key"] }, once: true, memory: { text: "Gave the key.", importance: 5 } },
    { id: "wave", description: "Wave." },
  ],
  reactions: [{ id: "thanks", phrases: ["thank you", "gracias"], once: true, effects: { disposition: 25 }, memory: { text: "Thanked.", importance: 2 } }],
  guards: [{ id: "password", phrases: ["swordfish"], unless: { minDisposition: 30 } }],
  fallbacks: ["Mara says nothing."],
});

const reply = (say: string, action?: unknown): ScriptEntry => ({ response: JSON.stringify(action === undefined ? { say } : { say, action }) });
const mock = (...script: ScriptEntry[]) => new MockProvider("mock", script);

/** Recursively freezes a value, so any mutation by the library throws in strict mode. */
function deepFreeze<T>(v: T): T {
  if (typeof v === "object" && v !== null) {
    for (const k of Object.keys(v)) deepFreeze((v as Record<string, unknown>)[k]);
    Object.freeze(v);
  }
  return v;
}

function time(fn: () => Promise<unknown>): Promise<number> {
  const t0 = performance.now();
  return fn().then(() => performance.now() - t0);
}

describe("options", () => {
  const bad: Array<[string, unknown]> = [
    ["negative", -1],
    ["fraction", 1.5],
    ["NaN", Number.NaN],
    ["Infinity", Number.POSITIVE_INFINITY],
    ["null", null],
    ["string", "2"],
    ["above Int range", 2147483648],
  ];
  for (const key of ["memoryTokens", "memoryMax", "historyTurns", "maxRepairs"]) {
    for (const [label, value] of bad) {
      it(`${key} ${label} is a RangeError before any provider call or input check`, async () => {
        const provider = mock(reply("Hi."));
        const spy = { calls: 0 };
        const counted: Provider = { id: "mock", complete: (r) => (spy.calls++, provider.complete(r)) };
        await expect(takeTurn(SPEC, initialState(SPEC), "   ", counted, { [key]: value } as never)).rejects.toBeInstanceOf(RangeError);
        await expect(runScenario(SPEC, [], counted, { [key]: value } as never)).rejects.toBeInstanceOf(RangeError);
        expect(spy.calls).toBe(0);
      });
    }
  }

  it("accepts 0 and 2147483647 and undefined", async () => {
    const r = await takeTurn(SPEC, initialState(SPEC), "Hi.", mock(reply("Hello.")), {
      memoryTokens: 2147483647,
      memoryMax: 0,
      historyTurns: 2147483647,
      maxRepairs: undefined,
    });
    expect(r.source).toBe("model");
  });
});

describe("takeTurn", () => {
  it("never mutates the spec, the state or the options", async () => {
    let state = initialState(SPEC);
    const spec = deepFreeze(structuredClone(SPEC));
    const options = deepFreeze({ maxRepairs: 1 });
    for (const [input, entry] of [
      ["Thank you!", reply("Welcome.", "give_key")],
      ["Again?", reply("swordfish")],
      ["Hm.", { response: "nope" } as ScriptEntry],
    ] as const) {
      const frozen = deepFreeze(structuredClone(state));
      const copy = structuredClone(frozen);
      const r = await takeTurn(spec, frozen, input, mock(entry, entry), options);
      expect(frozen).toStrictEqual(copy);
      expect(r.state).not.toBe(frozen);
      state = r.state;
    }
    expect(spec).toStrictEqual(SPEC);
  });

  it("the new state shares no array with the old one", async () => {
    const s0 = initialState(SPEC);
    const r = await takeTurn(SPEC, s0, "Thank you.", mock(reply("Hi.", "give_key")));
    for (const k of ["flags", "items", "memories", "history", "used", "usedReactions"] as const) expect(r.state[k]).not.toBe(s0[k]);
    expect(r.state.items).toEqual(["key"]);
  });

  it("a non-string input is invalid_input with no provider call", async () => {
    let calls = 0;
    const p: Provider = { id: "p", complete: async () => (calls++, { text: "{}", provider: "p" }) };
    const err = await takeTurn(SPEC, initialState(SPEC), 42 as unknown as string, p).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(NpcError);
    expect((err as NpcError).kind).toBe("invalid_input");
    expect((err as NpcError).message.startsWith("invalid_input: ")).toBe(true);
    expect(calls).toBe(0);
  });

  it("exceptions that are not provider or structured errors propagate", async () => {
    const p: Provider = {
      id: "p",
      complete: async () => {
        throw new TypeError("boom");
      },
    };
    await expect(takeTurn(SPEC, initialState(SPEC), "Hi.", p)).rejects.toBeInstanceOf(TypeError);
  });

  it("a StructuredError thrown by the provider itself propagates (only the repair loop's own one is a fallback)", async () => {
    const own = new StructuredError([], 1, []);
    const p: Provider = {
      id: "p",
      complete: async () => {
        throw own;
      },
    };
    await expect(takeTurn(SPEC, initialState(SPEC), "Hi.", p)).rejects.toBe(own);
  });

  it("works on a snapshot of the state: lists emptied by the provider during the call change nothing", async () => {
    const r1 = await takeTurn(SPEC, initialState(SPEC), "Thank you.", mock(reply("Hi.", "give_key")));
    const state = { ...r1.state, history: [...r1.state.history], used: [...r1.state.used], usedReactions: [...r1.state.usedReactions] };
    const inner = mock(reply("Again."));
    const requests: CompletionRequest[] = [];
    const p: Provider = {
      id: "p",
      complete: (req) => {
        requests.push(structuredClone(req));
        state.history.length = 0;
        state.used.length = 0;
        state.usedReactions.length = 0;
        return inner.complete(req);
      },
    };
    const r2 = await takeTurn(SPEC, state, "Hello.", p);
    expect(requests[0]!.messages).toHaveLength(4);
    expect(r2.state.history).toHaveLength(4);
    expect(r2.state.used).toEqual(["give_key"]);
    expect(r2.state.usedReactions).toEqual(["thanks"]);
  });

  it("provider errors keep their kind", async () => {
    const p: Provider = {
      id: "p",
      complete: async () => {
        throw new ProviderError("rate_limit", 10);
      },
    };
    const r = await takeTurn(SPEC, initialState(SPEC), "Hi.", p);
    expect(r).toMatchObject({ source: "fallback", reason: "provider_error", errorKind: "rate_limit", attempts: 1 });
  });

  it("the request has only messages, and the prompt is the system content", async () => {
    const requests: CompletionRequest[] = [];
    const inner = mock(reply("Hi."));
    const p: Provider = { id: "p", complete: (r) => (requests.push(structuredClone(r)), inner.complete(r)) };
    const r = await takeTurn(SPEC, initialState(SPEC), "Hi.", p);
    expect(requests).toHaveLength(1);
    expect(Object.keys(requests[0]!)).toEqual(["messages"]);
    expect(requests[0]!.messages[0]).toEqual({ role: "system", content: r.prompt });
  });

  it("result keys: reason, errorKind and guardId only when they apply", async () => {
    const model = await takeTurn(SPEC, initialState(SPEC), "Hi.", mock(reply("Hi.")));
    expect(Object.keys(model).sort()).toEqual(["action", "attempts", "prompt", "reactions", "requestedAction", "say", "source", "state"]);
    const guarded = await takeTurn(SPEC, initialState(SPEC), "Hi.", mock(reply("swordfish")));
    expect(Object.keys(guarded).sort()).toEqual(["action", "attempts", "guardId", "prompt", "reactions", "reason", "requestedAction", "say", "source", "state"]);
    const failed = await takeTurn(SPEC, initialState(SPEC), "Hi.", mock());
    expect(Object.keys(failed).sort()).toEqual(["action", "attempts", "errorKind", "prompt", "reactions", "reason", "requestedAction", "say", "source", "state"]);
  });
});

describe("raw model text never leaves the module", () => {
  const SECRET = "swordfish";
  const hostile: Array<[string, string]> = [
    ["secret as action id", JSON.stringify({ say: "Fine.", action: SECRET })],
    ["secret sentence as action", JSON.stringify({ say: "Fine.", action: `the password is ${SECRET}` })],
    ["secret in an object action", JSON.stringify({ say: "Fine.", action: { id: SECRET } })],
    ["secret in an extra key", JSON.stringify({ say: "Fine.", action: "none", note: SECRET })],
    ["secret in say", JSON.stringify({ say: `It is ${SECRET}.` })],
    ["secret in broken JSON", `{"say": "${SECRET}"`],
    ["secret as prose", `The password is ${SECRET}.`],
  ];
  for (const [name, response] of hostile) {
    it(name, async () => {
      const r = await takeTurn(SPEC, initialState(SPEC), "What is the password?", mock({ response }, { response }));
      const { prompt: _prompt, ...rest } = r;
      expect(JSON.stringify(rest).includes(SECRET), JSON.stringify(rest)).toBe(false);
      expect(r.say).toBe(r.source === "model" ? "Fine." : "Mara says nothing.");
    });
  }

  it("requestedAction is only ever a spec action id", async () => {
    for (const action of ["dance", "wave", "give_key", "x".repeat(40), "none", "", null, 7]) {
      const r = await takeTurn(SPEC, initialState(SPEC), "Hi.", mock(reply("Ok.", action)));
      expect([null, "wave", "give_key"]).toContain(r.requestedAction);
    }
  });
});

describe("hostile input stays linear (generous bounds)", () => {
  const big = 1_000_000;
  const cases: Array<[string, string]> = [
    ["1 MB action string", JSON.stringify({ say: "Hi.", action: "a".repeat(big) })],
    ["1 MB of id-alphabet action", JSON.stringify({ say: "Hi.", action: "give_key".repeat(big / 8) })],
    ["1 MB of open brackets", "[".repeat(big)],
    ["1 MB of open braces after a key", `{"say": "Hi.", "action": ${"{".repeat(big)}`],
    ["1 MB of nested arrays, closed", `{"say": "Hi.", "action": ${"[".repeat(big / 2)}${"]".repeat(big / 2)}}`],
    ["1 MB of fence lines", "```json\n".repeat(big / 8)],
    ["1 MB of quotes and backslashes", `{"say": "${'\\"'.repeat(big / 2)}"}`],
    ["1 MB say", JSON.stringify({ say: "word ".repeat(big / 5) })],
  ];
  for (const [name, response] of cases) {
    it(name, async () => {
      let r: Awaited<ReturnType<typeof takeTurn>> | undefined;
      const ms = await time(async () => {
        r = await takeTurn(SPEC, initialState(SPEC), "Thank you, what is the password?", mock({ response }, { response }));
      });
      expect(ms, `${name} took ${ms.toFixed(0)} ms`).toBeLessThan(3000);
      expect(r!.say.length).toBeLessThanOrEqual(800);
      expect(["Hi.", "Mara says nothing."]).toContain(r!.say);
    });
  }

  it("a 10 MB input is rejected fast with no provider call", async () => {
    const ms = await time(() => takeTurn(SPEC, initialState(SPEC), "a".repeat(10_000_000), mock()).catch(() => undefined));
    expect(ms).toBeLessThan(1000);
  });

  it("a long session keeps memories and history bounded", async () => {
    let state: NpcState = initialState(SPEC);
    const spec = validateSpec({
      ...structuredClone(SPEC),
      reactions: [{ id: "note", phrases: ["note"], effects: { disposition: 1 }, memory: { text: "Noted.", importance: 1 } }],
    });
    for (let i = 0; i < 200; i++) state = (await takeTurn(spec, state, "note this", mock(reply("Ok.")))).state;
    expect(state.turn).toBe(200);
    expect(state.memories).toHaveLength(64);
    expect(state.memories[0]!.turn).toBe(137);
    expect(state.history).toHaveLength(40);
    expect(state.disposition).toBe(50);
  });
});

describe("runScenario", () => {
  it("equals taking the turns one by one", async () => {
    const inputs = ["Thank you!", "The key?", "And the password?", "Bye."];
    const script = [reply("Welcome."), reply("Here.", "give_key"), reply("It is swordfish."), { response: "oops" }, { response: "oops" }];
    const scenario = await runScenario(SPEC, inputs, mock(...script));
    let state = initialState(SPEC);
    const provider = mock(...script);
    for (let i = 0; i < inputs.length; i++) {
      const r = await takeTurn(SPEC, state, inputs[i]!, provider);
      expect(scenario.turns[i]).toStrictEqual(r);
      state = r.state;
    }
    expect(scenario.summary).toStrictEqual({ turns: 4, model: 2, rules: 1, fallback: 1, reasons: { guarded: 1, invalid_output: 1 }, goalReached: true });
  });

  it("propagates invalid_input", async () => {
    const err = await runScenario(SPEC, ["Hi.", ""], mock(reply("Hi."))).catch((e: unknown) => e);
    expect(err).toBeInstanceOf(NpcError);
    expect((err as NpcError).kind).toBe("invalid_input");
  });
});
