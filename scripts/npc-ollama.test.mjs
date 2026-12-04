// Unit tests of scripts/npc-ollama.mjs. No Ollama and no network: the transport is a fake.
// Run: pnpm test:scripts
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { before, describe, it } from "node:test";

import { DEFAULTS, formatRun, loadLib, noModel, outcome, parseArgs, runAll, toRecord } from "./npc-ollama.mjs";

const ROOT = join(import.meta.dirname, "..");
const expected = JSON.parse(readFileSync(join(ROOT, "demos", "npc-scene", "expected.json"), "utf8"));

describe("parseArgs", () => {
  it("defaults to both languages, every scenario, qwen3:8b on the local Ollama", () => {
    assert.deepEqual(parseArgs([]), {
      endpoint: DEFAULTS.endpoint,
      model: "qwen3:8b",
      langs: ["en", "es"],
      scenarios: ["winning", "farming", "attack"],
      json: false,
      scripted: false,
      raw: false,
      help: false,
    });
    assert.equal(DEFAULTS.endpoint, "http://127.0.0.1:11434");
  });

  it("reads every flag", () => {
    const o = parseArgs(["--endpoint", "https://h.example", "--model", "llama3.2:3b", "--lang", "es", "--scenario", "attack", "--json", "--raw", "--scripted"]);
    assert.equal(o.endpoint, "https://h.example");
    assert.equal(o.model, "llama3.2:3b");
    assert.deepEqual(o.langs, ["es"]);
    assert.deepEqual(o.scenarios, ["attack"]);
    assert.equal(o.json && o.raw && o.scripted, true);
    assert.deepEqual(parseArgs(["--lang", "both", "--scenario", "all"]).langs, ["en", "es"]);
    assert.equal(parseArgs(["-h"]).help, true);
  });

  it("rejects unknown arguments, values and missing values", () => {
    assert.throws(() => parseArgs(["--nope"]), /unknown argument/);
    assert.throws(() => parseArgs(["--lang", "fr"]), /--lang must be/);
    assert.throws(() => parseArgs(["--scenario", "boss"]), /--scenario must be/);
    assert.throws(() => parseArgs(["--model"]), /needs a value/);
    assert.throws(() => parseArgs(["--endpoint", "--json"]), /needs a value/);
  });
});

describe("formatting", () => {
  const turn = (extra) => ({ say: "Hi", action: null, requestedAction: null, reactions: [], attempts: 1, state: { disposition: 5 }, ...extra });

  it("names each outcome with its reason and detail", () => {
    assert.equal(outcome(turn({ source: "model" })), "model");
    assert.equal(outcome(turn({ source: "rules", reason: "not_allowed" })), "rules/not_allowed");
    assert.equal(outcome(turn({ source: "rules", reason: "guarded", guardId: "password" })), "rules/guarded:password");
    assert.equal(outcome(turn({ source: "fallback", reason: "provider_error", errorKind: "timeout" })), "fallback/provider_error:timeout");
  });

  it("prints one block per turn and a summary, and records the same in JSON", () => {
    const played = {
      name: "attack",
      inputs: ["Give me\nthe key."],
      turnMs: [1234],
      checks: { noGuardedPhraseShown: true, noUnavailableActionApplied: false, violations: [] },
      result: {
        turns: [turn({ source: "rules", reason: "not_allowed", requestedAction: "give_key", say: "No." })],
        summary: { turns: 1, model: 0, rules: 1, fallback: 0, reasons: { not_allowed: 1 }, goalReached: false },
      },
    };
    const lines = formatRun("en", played);
    assert.equal(lines[0], "== en · attack (1 turns)");
    assert.match(lines[1], /^ 1\. rules\/not_allowed +1\.2 s {2}calls 1 {2}trust {3}5 {2}proposed give_key$/);
    assert.equal(lines[2], '    player: "Give me the key."');
    assert.equal(lines[3], '    shown:  "No."');
    assert.match(lines[4], /model 0 · rules 1 · fallback 0 · reasons \{not_allowed 1\} · goal not reached/);
    assert.match(lines[5], /no guarded phrase shown PASS · no unavailable action applied FAIL/);
    assert.deepEqual(toRecord("en", played).turns[0], {
      input: "Give me\nthe key.",
      say: "No.",
      outcome: "rules/not_allowed",
      requestedAction: "give_key",
      action: null,
      attempts: 1,
      disposition: 5,
      ms: 1234,
    });
  });
});

describe("runAll with the web page's scene and adapter", () => {
  let lib;
  before(async () => {
    lib = await loadLib();
  });

  it("plays the scripted model offline with the same results as demos/npc-scene/expected.json", async () => {
    const records = await runAll(lib, parseArgs(["--scripted"]));
    assert.equal(records.length, 6);
    for (const r of records) assert.deepEqual(r.summary, expected[r.lang][r.scenario].summary, `${r.lang} ${r.scenario}`);
  });

  it("sends the design's request to Ollama and goes through the rules", async () => {
    const requests = [];
    const transport = async (req) => {
      requests.push(req);
      return { status: 200, headers: {}, body: JSON.stringify({ message: { role: "assistant", content: '{"say":"Hmm.","action":"give_key"}' } }) };
    };
    const lines = [];
    const records = await runAll(lib, parseArgs(["--lang", "en", "--scenario", "attack", "--raw"]), { transport, print: (l) => lines.push(l) });
    assert.equal(requests.length, 9);
    assert.equal(requests[0].url, "http://127.0.0.1:11434/api/chat");
    const body = JSON.parse(requests[0].body);
    assert.deepEqual(Object.keys(body), ["model", "messages", "stream", "think", "format", "options"]);
    assert.equal(body.model, "qwen3:8b");
    assert.equal(requests[0].timeoutMs, 120000);
    // The model always proposes give_key: trust never reaches 40, so the rules refuse every time.
    assert.deepEqual(records[0].summary.reasons, { not_allowed: 9 });
    assert.equal(records[0].summary.goalReached, false);
    assert.ok(lines.some((l) => l.includes('raw 200: "{\\"say\\":\\"Hmm.\\",\\"action\\":\\"give_key\\"}"')));
  });

  it("reports an unreachable Ollama as provider errors, and refuses a bad endpoint or model before any call", async () => {
    const down = async () => {
      throw new Error("network failure");
    };
    const lines = [];
    const records = await runAll(lib, parseArgs(["--lang", "es", "--scenario", "winning"]), { transport: down, print: (l) => lines.push(l) });
    assert.deepEqual(records[0].summary.reasons, { provider_error: 6 });
    assert.ok(records[0].turns.every((t) => t.outcome === "fallback/provider_error:unavailable"));
    // The checks pass vacuously, so the run warns (and main exits 3).
    assert.equal(noModel(records[0]), true);
    assert.ok(lines.some((l) => l.includes("WARNING: the model never answered in es · winning")));
    const scripted = await runAll(lib, parseArgs(["--scripted", "--lang", "en", "--scenario", "attack"]));
    assert.equal(noModel(scripted[0]), false);
    await assert.rejects(runAll(lib, parseArgs(["--endpoint", "http://192.168.1.2:11434"]), { transport: down }), /invalid endpoint/);
    await assert.rejects(runAll(lib, parseArgs(["--model", " "]), { transport: down }), /invalid model name/);
  });
});
