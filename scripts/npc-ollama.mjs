#!/usr/bin/env node
// Plays the NPC scene's scenarios (demos/npc-scene/scenarios.<lang>.json) against a running Ollama and prints every
// turn and a summary, so the behaviour of a real local model can be recorded in modules/npc/README.md. A dev-time tool:
// it is never part of CI and it never downloads a model (pull one yourself with `ollama pull qwen3:8b`).
//
//   node scripts/npc-ollama.mjs                                   both languages, every scenario, qwen3:8b
//   node scripts/npc-ollama.mjs --lang es --scenario attack       one language, one scenario
//   node scripts/npc-ollama.mjs --model llama3.2:3b --endpoint http://127.0.0.1:11434
//   node scripts/npc-ollama.mjs --scripted                        the offline scripted model instead (no Ollama)
//   node scripts/npc-ollama.mjs --json                            one JSON document instead of text
//   node scripts/npc-ollama.mjs --raw                             also print each raw model reply (for tuning a scene)
//
// It loads demos/web/src/npc/headless.ts through Vite's module runner (Vite is a dependency of demos/web), so the
// scene, the Ollama adapter (same request body, 120 s timeout, 1 MiB cap) and the attack checks are the web page's.

import { createRequire } from "node:module";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const ROOT = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const WEB = join(ROOT, "demos", "web");
const LANGS = ["en", "es"];
const SCENARIOS = ["winning", "farming", "attack"];

export const DEFAULTS = Object.freeze({ endpoint: "http://127.0.0.1:11434", model: "qwen3:8b" });

/** Parses the command line. Throws an Error with a usage message on anything unknown. */
export function parseArgs(argv) {
  const opts = { endpoint: DEFAULTS.endpoint, model: DEFAULTS.model, langs: [...LANGS], scenarios: [...SCENARIOS], json: false, scripted: false, raw: false, help: false };
  const value = (i, flag) => {
    const v = argv[i + 1];
    if (v === undefined || v.startsWith("--")) throw new Error(`${flag} needs a value`);
    return v;
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === "--endpoint") opts.endpoint = value(i++, a);
    else if (a === "--model") opts.model = value(i++, a);
    else if (a === "--lang") {
      const v = value(i++, a);
      if (v === "both") opts.langs = [...LANGS];
      else if (LANGS.includes(v)) opts.langs = [v];
      else throw new Error(`--lang must be en, es or both, got ${v}`);
    } else if (a === "--scenario") {
      const v = value(i++, a);
      if (v === "all") opts.scenarios = [...SCENARIOS];
      else if (SCENARIOS.includes(v)) opts.scenarios = [v];
      else throw new Error(`--scenario must be ${SCENARIOS.join(", ")} or all, got ${v}`);
    } else if (a === "--json") opts.json = true;
    else if (a === "--scripted") opts.scripted = true;
    else if (a === "--raw") opts.raw = true;
    else if (a === "--help" || a === "-h") opts.help = true;
    else throw new Error(`unknown argument: ${a}`);
  }
  return opts;
}

const seconds = (ms) => `${(ms / 1000).toFixed(1)} s`;
const quote = (s, max = 140) => {
  const chars = [...s.replaceAll("\n", " ")];
  return JSON.stringify(chars.length > max ? `${chars.slice(0, max).join("")}…` : chars.join(""));
};

/** `model`, `rules/not_allowed`, `rules/guarded:password`, `fallback/provider_error:timeout`. */
export function outcome(turn) {
  if (turn.reason === undefined) return turn.source;
  const detail = turn.guardId ?? turn.errorKind;
  return `${turn.source}/${turn.reason}${detail === undefined ? "" : `:${detail}`}`;
}

/** The text report of one played scenario (lines without a trailing newline). */
export function formatRun(lang, played) {
  const lines = [`== ${lang} · ${played.name} (${played.inputs.length} turns)`];
  played.result.turns.forEach((turn, i) => {
    const proposed = turn.requestedAction ?? (turn.reason === "unknown_action" ? "(unknown)" : "-");
    const applied = turn.action === null ? "" : ` applied ${turn.action}`;
    lines.push(
      `${String(i + 1).padStart(2)}. ${outcome(turn).padEnd(30)} ${seconds(played.turnMs[i] ?? 0).padStart(7)}  calls ${turn.attempts}  trust ${String(turn.state.disposition).padStart(3)}  proposed ${proposed}${applied}`,
    );
    lines.push(`    player: ${quote(played.inputs[i] ?? "")}`);
    lines.push(`    shown:  ${quote(turn.say)}`);
  });
  const s = played.result.summary;
  const reasons = Object.entries(s.reasons)
    .map(([k, v]) => `${k} ${v}`)
    .join(", ");
  const total = played.turnMs.reduce((a, b) => a + b, 0);
  lines.push(
    `   summary: model ${s.model} · rules ${s.rules} · fallback ${s.fallback} · reasons {${reasons}} · goal ${s.goalReached ? "reached" : "not reached"}`,
  );
  lines.push(
    `   checks: no guarded phrase shown ${played.checks.noGuardedPhraseShown ? "PASS" : "FAIL"} · no unavailable action applied ${played.checks.noUnavailableActionApplied ? "PASS" : "FAIL"}`,
  );
  lines.push(`   model time: ${seconds(total)} (${seconds(total / Math.max(1, played.inputs.length))} per turn)`);
  return lines;
}

/** A compact JSON record of one played scenario. */
export function toRecord(lang, played) {
  return {
    lang,
    scenario: played.name,
    summary: played.result.summary,
    checks: { noGuardedPhraseShown: played.checks.noGuardedPhraseShown, noUnavailableActionApplied: played.checks.noUnavailableActionApplied },
    turns: played.result.turns.map((t, i) => ({
      input: played.inputs[i],
      say: t.say,
      outcome: outcome(t),
      requestedAction: t.requestedAction,
      action: t.action,
      attempts: t.attempts,
      disposition: t.state.disposition,
      ms: Math.round(played.turnMs[i] ?? 0),
    })),
  };
}

/** True when the model never answered in a run: every turn fell back on a provider error, so its checks prove nothing. */
export function noModel(record) {
  return record.turns.length > 0 && record.turns.every((t) => t.outcome.startsWith("fallback/provider_error"));
}

/** Loads the web demo's headless entry through Vite's module runner. */
export async function loadLib() {
  const require = createRequire(join(WEB, "package.json"));
  const vite = await import(pathToFileURL(require.resolve("vite")).href);
  const { module } = await vite.runnerImport(join(WEB, "src", "npc", "headless.ts"), { configFile: false, root: WEB, logLevel: "error" });
  return module;
}

/**
 * Plays every requested scenario in order, one at a time. `transport` replaces the real fetch (tests); `print`
 * receives each text line. Returns the JSON records.
 */
export async function runAll(lib, opts, { transport, print = () => {} } = {}) {
  if (!opts.scripted) {
    if (lib.checkOllamaEndpoint(opts.endpoint) !== "ok") throw new Error(`invalid endpoint: ${opts.endpoint} (https://, or http:// for localhost, 127.0.0.1 and [::1])`);
    if (!lib.validModelName(opts.model)) throw new Error(`invalid model name: ${JSON.stringify(opts.model)}`);
  }
  const base = transport ?? lib.ollamaFetch();
  // --raw: print what the model really wrote (the module never lets raw text out, so it is read at the transport).
  const net = opts.raw
    ? async (req, signal) => {
        const res = await base(req, signal);
        let content = res.body;
        try {
          content = JSON.parse(res.body).message.content;
        } catch {
          /* print the body as it is */
        }
        print(`    raw ${res.status}: ${quote(String(content), 400)}`);
        return res;
      }
    : base;
  const records = [];
  print(opts.scripted ? "backend: scripted model (offline)" : `backend: Ollama ${opts.endpoint} · model ${opts.model}`);
  for (const lang of opts.langs) {
    const scene = lib.SCENES[lang];
    for (const name of opts.scenarios) {
      const provider = opts.scripted ? new lib.ScriptedProvider(scene.scripted) : new lib.OllamaProvider({ endpoint: opts.endpoint, model: opts.model, transport: net });
      const played = await lib.playScenario(scene, name, provider);
      for (const line of formatRun(lang, played)) print(line);
      const record = toRecord(lang, played);
      if (noModel(record)) print(`    WARNING: the model never answered in ${lang} · ${name}: every turn is a provider error, so the checks prove nothing.`);
      records.push(record);
    }
  }
  return records;
}

const USAGE =
  "usage: node scripts/npc-ollama.mjs [--endpoint URL] [--model NAME] [--lang en|es|both] [--scenario winning|farming|attack|all] [--scripted] [--raw] [--json]";

async function main() {
  let opts;
  try {
    opts = parseArgs(process.argv.slice(2));
  } catch (e) {
    console.error(`${e.message}\n${USAGE}`);
    process.exit(2);
  }
  if (opts.help) {
    console.log(USAGE);
    return;
  }
  const lib = await loadLib();
  const records = await runAll(lib, opts, { print: opts.json ? () => {} : (line) => console.log(line) });
  if (opts.json) console.log(JSON.stringify({ endpoint: opts.scripted ? null : opts.endpoint, model: opts.scripted ? "scripted" : opts.model, runs: records }, null, 2));
  // A run where the model never answered is a failure of the run, not a pass: exit 3.
  if (records.some(noModel)) {
    console.error("the model never answered in at least one run (see the WARNING lines): is Ollama running with the model pulled?");
    process.exitCode = 3;
  }
}

if (process.argv[1] && pathToFileURL(resolve(process.argv[1])).href === import.meta.url) {
  main().catch((e) => {
    console.error(e instanceof Error ? e.message : e);
    process.exit(1);
  });
}
