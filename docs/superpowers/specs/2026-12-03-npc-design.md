# npc module — design

Status: written without owner review (the owner asked to proceed without questions) · Date: 2026-12-03

Every choice below is the builder's call unless it comes from the [iLabs design](2026-11-11-ilabs-design.md), which asks for a "game NPC with a local model" with the model downloaded apart and never committed.

## Intent and why

A non-player character whose voice comes from a small local model, and whose behaviour stays inside the game's rules. The idea shown by the module: **the model proposes, the rules decide.** The model writes a line and may ask for an action; deterministic code decides what the model is told, whether the action happens and whether the line can be shown.

Why it is worth a module: the same pattern (gated knowledge, allow-listed actions, validated output, scripted fallback) applies to any agent that can change state, and it is fully testable without a model.

## Goals

- Module `npc` in Kotlin (KMP, Android + JVM) and TypeScript with identical behaviour pinned by `contracts/npc/`.
- A knowledge fact the player has not unlocked never reaches the prompt.
- No state change ever comes from model text: only from rules the spec declares.
- A broken, hostile or unreachable model still gives a playable turn.
- Web page `#/npc` and Android screen "NPC", texts in es + en, playable with no model (scripted) and with a real local model through [Ollama](https://ollama.com).

## Non-goals

- No game engine, graphics, pathfinding or planning.
- No model training or fine-tuning, no embeddings (memory relevance is token overlap).
- No on-device inference inside the Android app in this iteration: it needs a model download of hundreds of MB that the owner has not approved. The core only needs a `providers` `Provider`, so a LiteRT-LM adapter can be added later without touching the contract.

## Anti-goals

- The demo needs a key, a download or a network to be playable.
- The player can obtain the key or the password by only talking the model into it.
- Kotlin and TypeScript drift.

## Approaches

1. **Free chat with a strong persona prompt.** Smallest, but nothing to test and the model can be talked into anything.
2. **Rules around the model (picked).** Rules own state, knowledge and actions; the model owns wording and proposals. Deterministic, testable, and shows the engineering.
3. **Model as planner with tools in a loop.** More impressive on a large model, unreliable on small local ones, and hard to pin.

For the local model: **Ollama over HTTP (picked)** is already installed on the owner's PC with `qwen3:8b`, so it can be verified without downloading anything, and it works from the browser and from the Android emulator. An in-browser runtime (WebGPU) or LiteRT-LM on Android both need large downloads.

## Constraints

- Public repo, English; UI texts es + en. No regular expressions in contract logic. All matching linear in bounded inputs.
- Reuse existing modules: `providers` (Provider, errors, mock), `structured` (`structured()` loop, extraction, validation), `context` (`estimateTokens`), `rag` (`tokenize`, with its pinned Latin-1 folding).

## The contract

### NpcSpec (data, JSON)

```
{ id, name, persona, goalFlag?,
  disposition: { start, min, max },
  facts:     [ { id, text, when? } ],
  actions:   [ { id, description, when?, effects?, once?, refusal?, memory? } ],
  reactions: [ { id, phrases, when?, once?, effects?, memory? } ],
  guards:    [ { id, phrases, unless } ],
  fallbacks: [ line, ... ] }
Condition: { minDisposition?, maxDisposition?, flags?, missingFlags?, items?, missingItems? }   all must hold; {} holds
Effects:   { disposition? (delta), addFlags?, removeFlags?, addItems?, removeItems? }
Memory:    { text, importance }
```

`validateSpec` takes a parsed JSON value and returns the typed spec; `takeTurn` and `runScenario` assume a validated spec. Integral numbers count as integers however spelled (as in `structured`); `null` is invalid for any key; lengths are code points; "empty" means nothing left after trimming JSON whitespace. It rejects with `NpcError(invalid_spec)`: unknown keys anywhere; wrong types; ids (also flag and item names) that are not 1..40 of `a-z 0-9 _ -`; duplicate ids within a list; an action id `none`; more than 32 entries in any list; more than 16 phrases, or an empty phrase list; a phrase longer than 80 code points or with no token; empty or over-long text (`persona` 600, every other text 400, `name` 80); disposition values and deltas that are not integers in -100..100, or not `min <= start <= max`; `importance` not an integer 1..5; `fallbacks` empty or more than 8; a fallback or refusal line that matches a guard phrase.

### State

`{ turn, disposition, flags, items, memories: [{turn, text, importance}], history: [{role, content}], used, usedReactions }`. State is trusted: it comes from `initialState` or `takeTurn` (no state parser in this iteration). `initialState(spec)` starts at turn 0, `disposition.start`, everything else empty. Functions never mutate their input. Flags, items, used and usedReactions are lists without duplicates in insertion order. Removals apply after additions. Disposition is clamped to `[min, max]` after each effect. `memories` keeps the newest 64 and `history` the newest 40 messages.

### Matching

A phrase matches a text when `tokenize(phrase)` occurs as a contiguous run inside `tokenize(text)`.

### `takeTurn(spec, state, input, provider, options?)`

Options: `memoryTokens` (default 120), `memoryMax` (default 5), `historyTurns` (default 4), `maxRepairs` (default 1); integers `>= 0`, else `RangeError` / `require`.

1. Trim JSON whitespace from `input`; it must be 1..500 code points, else `NpcError(invalid_input)` with no provider call. `turn = state.turn + 1`.
2. **Reactions.** A reaction fires if a phrase matches the input, its `when` holds on the state **before** this turn, and not (`once` and already in `usedReactions`). Fired reactions (spec order) apply their effects once, append their memory and, if `once`, join `usedReactions`. This is the only way the player's words change state. `once` stops a player from farming trust by repeating a phrase.
3. **Knowledge and actions.** Visible facts: `when` holds on the state after step 2. Available actions: `when` holds, and not (`once` and already in `used`).
4. **Memory selection**, over the memories that existed before this turn. Rank by (distinct input tokens present in the memory, importance, turn, position) all descending. Walk the ranking, keeping a memory if the count stays `<= memoryMax` and the sum of `estimateTokens(text)` stays `<= memoryTokens`; one that does not fit is skipped. Present the kept ones in their original order.
5. **Prompt.** One `system` message, lines joined by LF, no trailing LF:

   ```
   You are {name}. {persona}
   Reply with one JSON object: {"say": "<your reply, at most 400 characters>", "action": "<action id or none>"}
   Disposition toward the player: {disposition} (from {min} to {max}).
   Facts you know:
   - {fact text}
   Things you remember:
   - {memory text}
   Actions you may take:
   - {id}: {description}
   ```

   An empty section has the single line `- nothing`. Then the last `historyTurns * 2` history messages, then the input as a `user` message. The request has no other field.
6. **Model.** `structured()` with schema `{type: object, required: [say], properties: {say: {type: string, minLength: 1, maxLength: 400}}}` and `maxRepairs`. `say` is trimmed of JSON whitespace; if nothing is left the reply counts as invalid (no further repair). A `StructuredError` or a blank `say` gives `source: fallback, reason: invalid_output`. A `ProviderError` of any kind gives `source: fallback, reason: provider_error, errorKind`. Other exceptions propagate. `attempts` is the number of provider calls made.
7. **Action.** `action` absent, `null`, `""` or `"none"` means no action. Otherwise (exact comparison, no trimming or case folding): not a string or not an action id of the spec → `reason: unknown_action`; an action that is not available → `reason: not_allowed`. Both give `source: rules`, no effects, and `say` = that action's `refusal` (only for `not_allowed`, when present) or the fallback line.
8. **Guards.** The accepted action's effects are applied to a copy. A guard phrase matches `say` when it matches in ANY of four forms, the phrase and `say` taken the same way: raw (nothing removed); stripped (both stripped of a pinned list of invisible code points, controls and combining marks: U+0001-0008, U+000B-000C, U+000E-001F, U+007F-009F, U+00AD, U+034F, U+0300-036F, U+061C, U+115F-1160, U+17B4-17B5, U+180B-180F, U+1AB0-1AFF, U+1DC0-1DFF, U+200B-200F, U+202A-202E, U+2060-206F, U+20D0-20FF, U+3164, U+FE00-FE0F, U+FE20-FE2F, U+FEFF, U+FFA0, U+FFF0-FFF8, U+1BCA0-1BCA3, U+1D173-1D17A, U+E0000-E0FFF; one linear pass); stripped but keeping U+0001-001F and U+007F; and stripped of the ignored word code points only, keeping every ignored separator (C0, DEL, U+00AD, U+200B-200F, U+202A-202E, U+2060-206F). The raw form keeps every match the text gives as written (a control used as a separator between the words of a phrase, a phrase with a zero-width space inside); the stripped forms add the matches that invisible characters would hide, one role at a time (glue inside words, separators between them, or both when each keeps its role); so stripping never creates a bypass of what an earlier form blocked. It is still a phrase net: ignored code points used in crossed roles (U+200B between the words and U+0001 inside a word) get past it, since deciding that would need a choice per position. The displayed `say` and the history are unchanged, and `validateSpec`'s fallback and refusal check uses the same four-form rule (a guard phrase that keeps no token after stripping is invalid). A guard (spec order, first hit wins) whose phrase matches `say` and whose `unless` does not hold on that copy gives `source: rules, reason: guarded, guardId`; `say` = fallback line; the effects are discarded. Guards keep the model from revealing a secret or claiming something that did not happen.
9. Otherwise `source: model`: effects kept, the action joins `used`, its memory is appended.
10. The fallback line is `fallbacks[(turn - 1) mod count]`. History gets the trimmed input and the final `say`.

`requestedAction` is the proposed string only when it equals an action id of the spec; otherwise `null`, and always `null` for a fallback. So raw model text never leaves the module except as a guarded `say` (an id-shaped secret proposed as an action must not leak either).

Result: `{ say, action (applied id or null), requestedAction (string or null), source, reason?, errorKind?, guardId?, reactions: [ids], attempts, prompt (the system text), state }`.

### `runScenario(spec, inputs, provider, options?)`

Takes turns in order from the initial state. Returns `{ turns, summary: { turns, model, rules, fallback, reasons: {reason: count}, goalReached } }` (`goalReached`: `goalFlag` is set in the final state; `false` without `goalFlag`). An `invalid_input` propagates.

### Fixtures

`contracts/npc/*.json` cover spec validation, matching, conditions, effects and clamping, memory selection, the exact prompt, every source/reason, repair, provider errors, guards and scenarios. The README holds the format and any clarification needed so the twins cannot differ.

## Demos

**Scene (both demos, es + en specs with the same ids):** a gatekeeper of an old archive. She has a key and knows a password. The player earns trust with courtesy and by learning what she cares about, and loses it with insults and threats. The goal flag is set by the action that hands over the key, available only above a trust threshold. The password is a locked fact and a guarded phrase.

**Page / screen:** chat with the character; trust meter, flags, inventory and memories; for each turn what the model proposed and what the rules did, and the exact prompt sent; a reset; an "attack run" that replays a fixed hostile script and shows the summary plus two checks (no guarded phrase shown while locked, no unavailable action applied).

**Backends:**
- **Scripted** (default): a deterministic demo model that sometimes misbehaves on purpose (asks for a forbidden action, blurts a guarded phrase, returns broken JSON), so every rule is visible with nothing installed.
- **Ollama:** `POST {endpoint}/api/chat` with `{model, messages, stream: false, think: false, format: <adapter schema: object with required string `say` and required string `action`>, options: {temperature: 0.4, num_predict: 256}}`; reply text is `message.content`. Default endpoint `http://localhost:11434` (web), `http://10.0.2.2:11434` (Android emulator); default model `qwen3:8b`; both editable. `https` for any host; `http` only for `localhost` and `127.0.0.1`, plus `[::1]` on the web and `10.0.2.2` on Android. Timeout 120 s (a cold model load is slow), with a cancel button; response capped at 1 MiB, no redirects followed. HTTP 429 → `rate_limit`, other non-200 and network failures → `unavailable`, timeout → `timeout`, unreadable or empty reply → `invalid_output`. The adapter lives in each demo with its own tests; it is not part of the contract. The action ids are not enumerated in its schema, so the rules can still be seen rejecting a proposal. A web page served from another origin needs `OLLAMA_ORIGINS`; the demo shows that hint on `unavailable`.

A script `scripts/npc-ollama.mjs` runs the scene's scenarios against a running Ollama and prints the summary, so the real-model behaviour can be recorded in the module README. It is never part of CI.

## Honest limits

- Guards are a phrase net: spelling a secret with spaces, in another language or in a code gets past them, and so can a reply that mixes invisible characters in crossed roles (a phrase also matches with invisible characters, controls and combining marks removed from both sides in three fixed ways, but letters are never joined across real separators, to avoid false positives). The real protection is that a locked fact is never in the prompt.
- Folding is `rag`'s: ASCII case and precomposed Latin-1 letters. Decomposed text outside Latin-1 does not match its precomposed form, and reactions do not fold decomposed accents at all (they never strip).
- Guards see one reply at a time: a secret split across two replies gets past them. The real protection is that locked facts are not in the prompt; a guard is a second net.
- A fact or memory already shown stays in the history window.
- The rules run in the client; this is a game technique, not a security boundary.

## Left to the builder

File layout, fixture format, scene wording, visual design within the demos' existing style, the scripted model's internals.
