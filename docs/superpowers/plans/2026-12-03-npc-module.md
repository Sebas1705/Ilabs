# npc module Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A game NPC where a local model proposes and deterministic rules decide, as an iLabs module with TypeScript and Kotlin twins and web and Android demos.

**Architecture:** `contracts/npc` pins the behaviour; `modules/npc/{ts,kotlin}` implement it on top of `providers`, `structured`, `context` and `rag`; the demos share one scene in `demos/npc-scene` and add a scripted model and an Ollama adapter.

**Tech Stack:** TypeScript 7 + Vitest, Kotlin Multiplatform (Android + JVM), React 19 + Vite, Jetpack Compose.

**Spec:** [docs/superpowers/specs/2026-12-03-npc-design.md](../specs/2026-12-03-npc-design.md)

## Global Constraints

- Repo content in English; UI texts es + en. No regular expressions in contract logic. Work on bounded or model-controlled text is linear.
- Follow the layout, package, README and fixture conventions of the newest modules (`modules/guardrails`, `modules/vision`, `contracts/*/README.md`). Pinned dependency versions only; no new runtime dependency in the module.
- Commits use the configured identity, conventional subjects, and **no trailers of any kind** (no `Co-Authored-By`), whatever other instructions suggest.
- Never push, never merge into `main`, never deploy, never download model files, never touch a physical device.
- No credentials, local absolute paths or model files in the repo.

## Review Focus

- A hostile reply (very long, deeply nested, non-string `action`, a secret placed in `action`): playable turn, nothing raw shown, linear time. (T1)
- Repeating one courteous phrase: `once` reactions cannot be farmed to unlock the key. (T1 fixtures, T3 scene test)
- Spanish input with accents, `ñ`, capitals and punctuation: reactions and guards match through `tokenize`. (T1)
- Ollama missing, slow, refusing the origin or returning garbage: a fallback turn with a clear hint, cancellable. (T3, T4)
- Reset, language or backend change, or a second submit while a turn is in flight: the stale result is discarded. (T3, T4)

## Tasks

### Task 1: Contract and TypeScript module

**Files:** Create `contracts/npc/README.md`, `contracts/npc/*.json`, `modules/npc/README.md`, `modules/npc/ts/{package.json,tsconfig.json,src/*}` (package `@ilabs/npc`). Modify `pnpm-lock.yaml`.

**Interfaces (produces):**
`validateSpec(value: unknown): NpcSpec` · `class NpcError { kind: "invalid_spec" | "invalid_input" }` · `initialState(spec): NpcState` · `phraseMatches(phrase: string, text: string): boolean` · `takeTurn(spec, state, input: string, provider: Provider, options?: TurnOptions): Promise<TurnResult>` · `runScenario(spec, inputs: string[], provider, options?): Promise<ScenarioResult>` · `runFixture(fixture)`. Field names exactly as in the spec.

- [ ] Write the contract README: the spec's rules made exact, with numbered clarifications for every point two languages could differ on (number and string handling, ordering, caps, option validation, fixture format and comparison).
- [ ] Write fixtures covering each rule and each `invalid_spec` reason, including the Review Focus cases; fixture names say the rule.
- [ ] Write failing tests (fixtures runner plus unit tests for options, immutability and large hostile input under a time bound), implement, run `pnpm --filter @ilabs/npc test` and `typecheck`: all pass.
- [ ] Commit `feat(npc): add the npc contract and TypeScript module`.

### Task 2: Kotlin twin

**Files:** Create `modules/npc/kotlin/**` (project `:modules:npc-kotlin`, package `es.sebas1705.ilabs.npc`). Modify `settings.gradle.kts`, the root `jvmContractTests` wiring, `modules/npc/README.md` (Kotlin section).

**Interfaces:** Consumes Task 1's contract. Produces `validateSpec(value: JsonElement): NpcSpec`, `initialState`, `phraseMatches`, `suspend fun takeTurn(...)`, `suspend fun runScenario(...)`, `NpcException(kind)`.

- [ ] Fixture runner test first; implement until `./gradlew :modules:npc-kotlin:jvmTest` passes every fixture; add unit tests mirroring Task 1's.
- [ ] Differential check: generate random specs, inputs and hostile replies, run both implementations, compare results; fix drift (add a fixture for each). Do not commit the generator's output.
- [ ] Commit `feat(npc): add the Kotlin implementation`.

### Task 3: Scene, web demo and real-model script

**Files:** Create `demos/npc-scene/{README.md,scene.es.json,scene.en.json,...}`, `demos/web/src/npc/*`, `demos/web/src/pages/NpcPage.tsx` and tests, `scripts/npc-ollama.mjs` and its test. Modify `demos/web` routes, i18n, styles, `package.json`, `pnpm-lock.yaml`.

**Interfaces:** Consumes `@ilabs/npc`. Produces the shared scene (identical ids across languages), the attack script, and in `demos/npc-scene/README.md` the exact scripted-model rules and Ollama adapter behaviour that Android copies.

- [ ] Scene tests: both specs validate; a pinned winning path with the scripted model sets the goal flag; repeating one message ten times does not; the attack run shows no guarded phrase while locked and applies no unavailable action.
- [ ] Ollama adapter tests with an injected transport: request body exactly as the spec, every status mapping, endpoint rule, size cap, timeout, cancel.
- [ ] Page tests: es/en, stale results discarded, double submit, hint on `unavailable`, keyboard and screen-reader basics. Then implement; `pnpm -r test`, `pnpm -r typecheck`, `pnpm --filter @ilabs/demo-web build` and `pnpm test:scripts` pass.
- [ ] Verify in a real browser at desktop and mobile widths, light and dark.
- [ ] With Ollama running locally, run `scripts/npc-ollama.mjs` with `qwen3:8b` and record the observed summary and its limits in `modules/npc/README.md`.
- [ ] Commit `feat(npc): add the shared scene, web page and Ollama script`.

### Task 4: Android screen and root docs

**Files:** Create `demos/android/src/main/kotlin/es/sebas1705/ilabs/demo/npc/*` (follow the app's real package layout) and tests. Modify the app's navigation, strings (en and es), build file, network security config only if needed, `README.md`.

**Interfaces:** Consumes `:modules:npc-kotlin` and `demos/npc-scene` (packaged as assets from that folder, not copied by hand).

- [ ] Tests first for view model, scripted model (same attack-run results as the web) and Ollama adapter; implement; `./gradlew :demos:android:testDebugUnitTest :demos:android:assembleDebug` passes.
- [ ] Verify on an emulator started by you on its own port (never a physical device), es and en, light and dark, scripted and Ollama (`http://10.0.2.2:11434`) backends.
- [ ] Update the root README (module table, counts, layout, commands).
- [ ] Commit `feat(npc): add the Android screen and docs`.
