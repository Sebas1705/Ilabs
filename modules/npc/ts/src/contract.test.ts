import { readdirSync, readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import { runFixture, type Fixture } from "./contract.js";

const dir = join(dirname(fileURLToPath(import.meta.url)), "../../../../contracts/npc");
const files = readdirSync(dir)
  .filter((f) => f.endsWith(".json"))
  .sort();
const fixtures: Fixture[] = files.map((f) => JSON.parse(readFileSync(join(dir, f), "utf8")) as Fixture);
const base = (kind: string): Fixture => structuredClone(fixtures.find((f) => f.setup.kind === kind && !Object.hasOwn(f.expect, "error"))!);

describe("npc contract fixtures", () => {
  it("loads all fixtures", () => {
    expect(fixtures.length).toBeGreaterThanOrEqual(221);
  });

  it("every file is name.json, written as JSON.stringify(fixture, null, 2) plus LF (one documented exception)", () => {
    for (const f of files) {
      const raw = readFileSync(join(dir, f), "utf8");
      const fx = JSON.parse(raw) as Fixture;
      expect(`${fx.name}.json`).toBe(f);
      if (fx.name === "spec-valid-integral-spellings") continue;
      expect(raw, f).toBe(JSON.stringify(fx, null, 2) + "\n");
    }
  });

  for (const fx of fixtures) {
    it(fx.name, async () => {
      const run = await runFixture(fx);
      expect(run.actual).toStrictEqual(fx.expect);
      // Harness rules on what the provider received.
      for (const req of run.requests) expect(Object.keys(req)).toEqual(["messages"]);
      if (fx.setup.kind === "turn" && !Object.hasOwn(fx.expect, "error")) {
        const result = (fx.expect as { result: { attempts: number } }).result;
        expect(run.requests).toHaveLength(result.attempts);
        const first = run.requests[0]!.messages;
        run.requests.forEach((req, k) => {
          // A repair request is the first request followed by (assistant reply, user repair) pairs.
          expect(req.messages.slice(0, first.length)).toStrictEqual(first);
          expect(req.messages.slice(first.length).map((m) => m.role)).toEqual(Array.from({ length: k }, () => ["assistant", "user"]).flat());
        });
      }
    });
  }
});

describe("malformed fixtures", () => {
  const cases: Array<[string, () => unknown, string]> = [
    ["not an object", () => [], "invalid fixture: wrong type: fixture"],
    ["unknown top-level key", () => ({ ...base("spec"), extra: 1 }), "invalid fixture: unknown key: extra"],
    ["missing expect", () => ({ name: "x", setup: base("spec").setup }), "invalid fixture: missing key: expect"],
    ["name not a string", () => ({ ...base("spec"), name: 3 }), "invalid fixture: wrong type: name"],
    ["unknown setup kind", () => ({ ...base("spec"), setup: { kind: "bogus" } }), "invalid fixture: unknown setup kind: bogus"],
    ["prototype setup kind", () => ({ ...base("spec"), setup: { kind: "constructor" } }), "invalid fixture: unknown setup kind: constructor"],
    ["missing setup kind", () => ({ ...base("spec"), setup: { spec: {} } }), "invalid fixture: missing key: kind"],
    ["unknown setup key", () => ({ ...base("match"), setup: { ...base("match").setup, extra: 1 } }), "invalid fixture: unknown key: extra"],
    ["missing setup key", () => ({ ...base("match"), setup: { kind: "match", phrase: "a" } }), "invalid fixture: missing key: text"],
    ["phrase not a string", () => ({ ...base("match"), setup: { kind: "match", phrase: 1, text: "a" } }), "invalid fixture: wrong type: phrase"],
    ["expect of another kind", () => ({ ...base("match"), expect: { valid: true } }), "invalid fixture: expect has neither the keys of its kind nor error"],
    ["unknown expect key", () => ({ ...base("match"), expect: { matches: true, extra: 1 } }), "invalid fixture: unknown key: extra"],
    [
      "script entry without response or error",
      () => {
        const fx = base("turn");
        (fx.setup as Record<string, unknown>)["provider"] = { script: [{ response: "x" }, {}] };
        return fx;
      },
      "invalid fixture: script entry 2 of provider mock has neither response nor error",
    ],
    [
      "unknown provider error kind",
      () => {
        const fx = base("turn");
        (fx.setup as Record<string, unknown>)["provider"] = { script: [{ error: { kind: "boom" } }] };
        return fx;
      },
      "invalid fixture: unknown provider error kind: boom",
    ],
    [
      "option not an integer",
      () => {
        const fx = base("turn");
        (fx.setup as Record<string, unknown>)["options"] = { memoryMax: 1.5 };
        return fx;
      },
      "invalid fixture: wrong type: memoryMax",
    ],
    [
      "unknown option",
      () => {
        const fx = base("turn");
        (fx.setup as Record<string, unknown>)["options"] = { temperature: 1 };
        return fx;
      },
      "invalid fixture: unknown key: temperature",
    ],
    [
      "state missing a key",
      () => {
        const fx = base("turn");
        (fx.setup as Record<string, unknown>)["state"] = { turn: 0, disposition: 0, flags: [], items: [], memories: [], history: [], used: [] };
        return fx;
      },
      "invalid fixture: missing key: usedReactions",
    ],
    [
      "state history role",
      () => {
        const fx = base("turn");
        (fx.setup as Record<string, unknown>)["state"] = {
          turn: 0,
          disposition: 0,
          flags: [],
          items: [],
          memories: [],
          history: [{ role: "tool", content: "x" }],
          used: [],
          usedReactions: [],
        };
        return fx;
      },
      "invalid fixture: wrong type: role",
    ],
    [
      "inputs not an array",
      () => {
        const fx = base("scenario");
        (fx.setup as Record<string, unknown>)["inputs"] = "Hi.";
        return fx;
      },
      "invalid fixture: wrong type: inputs",
    ],
    [
      "negative state turn",
      () => {
        const fx = base("turn");
        (fx.setup as Record<string, unknown>)["state"] = { turn: -1, disposition: 0, flags: [], items: [], memories: [], history: [], used: [], usedReactions: [] };
        return fx;
      },
      "invalid fixture: wrong type: turn",
    ],
    ["unknown error kind", () => ({ ...base("spec"), expect: { error: { kind: "invalid_options" } } }), "invalid fixture: wrong type: kind"],
    [
      "error expectation of turn without calls",
      () => {
        const fx = base("turn");
        fx.expect = { error: { kind: "invalid_input" } };
        return fx;
      },
      "invalid fixture: missing key: calls",
    ],
  ];
  for (const [name, make, message] of cases) {
    it(name, async () => {
      await expect(runFixture(make() as Fixture)).rejects.toThrow(message);
    });
  }
});
