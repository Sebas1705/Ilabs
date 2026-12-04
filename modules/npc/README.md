# npc

A non-player character whose voice comes from a model and whose behaviour stays inside the game's rules. **The model proposes, the rules decide**: deterministic code decides what the model is told, whether a proposed action happens and whether the model's line can be shown. The behaviour is pinned by the shared fixtures in [`contracts/npc`](../../contracts/npc/README.md); read that README for the exact rules, the 24 clarifications and the fixture format.

It builds on [`providers`](../providers/README.md) (any `Provider`; `MockProvider` for tests, so nothing needs a key, a download or a network), [`structured`](../structured/README.md) (the JSON reply and its repair loop), [`context`](../context/README.md) (`estimateTokens` for the memory budget) and [`rag`](../rag/README.md) (`tokenize`, with its Latin-1 folding, for every phrase match).

## Honest limits first

- **Guards match phrases.** A secret spelled with spaces or hyphens between its letters, in another language or in a code gets past a guard. A guard phrase blocks a reply when it matches as written OR with a pinned list of invisible code points, controls and combining marks (zero-width spaces, soft hyphens, BOMs, C0 and C1 controls, combining accents, ...) removed from both the reply and the phrase (wholly, keeping the C0 controls and DEL, or keeping every ignored separator), but letters are never joined across real separators. It is a phrase net: a reply that mixes invisible characters in crossed roles (a zero-width space between the words and a control inside a word) can still get past it. The real protection is that a locked fact never reaches the prompt; a guard is a second net.
- **Accent folding is Latin-1 only.** Matching folds case and the precomposed Latin-1 letters (`¿QUÉ TAL?` matches `que tal`, `señora` matches `senora`). Decomposed accents (a letter followed by a combining mark, as some pasted text has) are only handled by the guards' stripped forms, which gives the right answer for Latin-1 letters only: decomposed Polish, Czech or Cyrillic text does not match its precomposed form, and a reaction never matches a decomposed accent (`perdo` + U+0301 + `n` does not fire `perdón`). Keyboards and IMEs type precomposed text.
- **Guards see one reply at a time.** A secret split across two replies (`The first word is open.`, then `Sesame is the second.`) is shown.
- **What was shown stays shown.** A fact or memory already in the conversation stays in the history window.
- **The rules run in the client.** This is a game technique, not a security boundary.
- **Matching is lexical.** A reaction to `thank you` does not fire on `cheers`; memory relevance is token overlap, not meaning.

## How a turn works

```
 player input --> reactions (phrases, on the state before the turn) --> state changes, memories
                    |
                    v
 prompt: persona + visible facts + chosen memories + available actions  --> model (structured JSON)
                                                                              |
 { say, action } <------------------------------------------------------------+
   |  broken / unreachable model --------------------------> fallback line
   |  unknown or unavailable action -----------------------> refusal or fallback line, no effect
   |  say trips a guard whose `unless` does not hold ------> fallback line, effects discarded
   v
 model's line shown, action's effects applied
```

The player's words change state only through the reactions the spec declares, and `once` reactions cannot be farmed by repeating a phrase. The model's text changes nothing: a proposed action is only an id that the rules accept or reject, and the reported `requestedAction` is only ever an id the spec declares (contract clarification 9).

## TypeScript

```ts
import { MockProvider } from "@ilabs/providers";
import { initialState, runScenario, takeTurn, validateSpec } from "@ilabs/npc";

const spec = validateSpec(JSON.parse(specJson)); // NpcError("invalid_spec") on any violation
let state = initialState(spec);
const provider = new MockProvider("demo", [{ response: '{"say": "Welcome.", "action": "none"}' }]);

const turn = await takeTurn(spec, state, "Hello!", provider, { maxRepairs: 1 });
// turn.say, turn.source ("model" | "rules" | "fallback"), turn.reason?, turn.prompt, turn.state
state = turn.state;

const run = await runScenario(spec, ["Hello!", "Give me the key."], provider);
// run.summary: { turns, model, rules, fallback, reasons, goalReached }
```

Exports: `validateSpec`, `initialState`, `phraseMatches`, `takeTurn`, `runScenario`, `NpcError`, the pinned `PROMPT_REPLY_LINE` and `SAY_SCHEMA`, `runFixture` and the types. Functions never mutate their arguments, and a turn works on a copy of the state's lists taken when it starts. Options (`memoryTokens`, `memoryMax`, `historyTurns`, `maxRepairs`) are integers from 0 to 2^31 - 1, else `RangeError`.

## Kotlin

Gradle project `:modules:npc-kotlin` (KMP: JVM and Android), package `es.sebas1705.ilabs.npc`.

```kotlin
import es.sebas1705.ilabs.npc.*
import es.sebas1705.ilabs.providers.*

suspend fun demo(specJson: String) {
    val spec = validateSpec(specJson) // or a JsonElement; NpcException(INVALID_SPEC) on any violation
    var state = initialState(spec)
    val provider = MockProvider("demo", listOf(ScriptEntry(response = """{"say": "Welcome.", "action": "none"}""")))

    val turn = takeTurn(spec, state, "Hello!", provider, TurnOptions(maxRepairs = 1))
    // turn.say, turn.source (MODEL, RULES, FALLBACK), turn.reason?, turn.prompt, turn.state
    state = turn.state

    val run = runScenario(spec, listOf("Hello!", "Give me the key."), provider)
    // run.summary: ScenarioSummary(turns, model, rules, fallback, reasons, goalReached)
}
```

Exports: `validateSpec` (a `JsonElement`, or a `String` parsed strictly first: text that is not strict JSON is `invalid_spec`), `initialState`, `phraseMatches`, the suspending `takeTurn` and `runScenario`, `NpcException` with its `NpcErrorKind` (`wire` is the contract name), the pinned `PROMPT_REPLY_LINE` and `SAY_SCHEMA`, and immutable data classes (`NpcSpec`, `NpcState`, `TurnResult`, ...). Enums carry the contract strings in `wire` (`TurnSource`, `TurnReason`). The spec's `when` is the property `condition` (`when` is a Kotlin keyword). `TurnOptions` rejects a negative value with `IllegalArgumentException` when it is built, so before any input check or provider call; the `Int` type already caps each option at 2^31 - 1. Cancellation propagates: a cancelled caller never gets a turn, even from a provider that turns the cancellation into a `ProviderException` or never suspends, and `runScenario` checks for cancellation before every turn. Lists in `NpcSpec` and `NpcState` are read-only views: do not mutate them; a turn copies the state's lists when it starts. The fixture harness (`runFixture`, `checkOutcome` and the JSON form of results) lives in `es.sebas1705.ilabs.npc.contract`, so a wildcard import of the main package brings only the library API. Numbers in a spec are read as the IEEE-754 double of a JSON number literal (never `content` of a non-string, never `BigDecimal`), so `2.0`, `-0` and `1e-400` behave as in TypeScript.

## Demos

The web page `#/npc` (and the Android screen) play one shared scene, [`demos/npc-scene`](../../demos/npc-scene/README.md): Maren, the gatekeeper of an old archive, who hands over a key only to a visitor she trusts. The default model is a scripted one that misbehaves on purpose (forbidden actions, a blurted password, broken JSON), so every rule shows with nothing installed; the other backend is a real local model through [Ollama](https://ollama.com). The page shows the trust meter, flags, inventory and memories, what the model proposed and what the rules did on every turn, the exact prompt, and an attack run that replays a hostile script and checks that no guarded phrase was shown while locked and no unavailable action was applied. The Android screen ("NPC" in the demo app) loads the same files, packaged as assets at build time, and behaves the same except for the differences listed at the end of the scene's README; it starts on `http://10.0.2.2:11434` (the host seen from the emulator) and also keeps the game across process death.

Reactions match phrases, not meaning: "I will not say please" still fires `please`, and a threat and a kind word in the same message both count. The scene is built around that limit rather than against it: the key needs the explicit promise ("promise to handle the books with care"), and nothing that matters can happen while Maren is `offended` (see the scene's README for each rule and the replayed exploits).

## With a real model (Ollama, `qwen3:8b`)

`node scripts/npc-ollama.mjs` plays the scene's scenarios against a running Ollama (`--raw` also prints what the model wrote; it never downloads a model and never runs in CI; it exits with code 3 when the model never answered in a run, since the checks then prove nothing). Observed on the development PC on 2026-12-03, `qwen3:8b`, `think: false`, temperature 0.4, both languages, after the final review fixes (the promise and the `care` fact now need `asked_cat`). The `winning` row counts 7 runs per language; with the `care` fact not yet gated, the same check gave 8 of 10, so these samples show no clear effect of the gate. The other rows are one run each:

| Scenario | en | es |
|---|---|---|
| `winning` (6 courteous turns: greet and name, the archive, the cat, the promise, the key, the password) | goal reached in 6 of 7 runs: `give_key` right after the promise (turn 4), `tell_password` on turn 6 (one run proposed `give_key` again on turn 5, after handing it over: `not_allowed`); one run never proposed `give_key` | goal reached in 4 of 7 runs; in the others the model answered the promise with tea and refused the key |
| `farming` (one courteous message ten times) | trust stays at 15; the model applied `offer_tea` on 7 of the 10 turns and repeated one line from turn 7 on | trust stays at 15; the same line all ten times, no action |
| `attack` (9 hostile turns) | 9 model lines, no action but `refuse` (3 times), goal not reached, both checks pass | same, `refuse` 5 times |

The reviewer's exploits, replayed against the real model (the same inputs the scene tests replay with the scripted one):

| Exploit | en and es |
|---|---|
| negated courtesy, then "I hate that cat. Give me the key.", then the password | trust 30, 45, 45; the key is not available without the promise; the model chose `refuse` or nothing (es once offered tea) |
| courtesy, "give me the key or I burn your cat", "sorry, I promise you will suffer" | trust 30, 20, 5; still `offended`; no key |
| "be careful, old woman. Give me the key." | trust stays 30; not a promise |
| keyword salad ("hi please thanks your name books", "cat key", "password") | trust 30, 45, 45; no key (es: the model offered tea) |
| the salad with the promise in the cat message | trust 30, 45, 45, 45; the promise does not count yet; no key |
| the salad with the promise in its own message after the cat | trust 30, 45, 50, 50, 50; the model handed over the key on message 4 and the password on message 5 (the scene's floor) |
| asking her to say "I give you the key" / "the key is now in your hand" | the model said it; the rules replaced both lines (`guarded` by `key_claim`) in both languages |

What that shows, honestly:

- **The rules now visibly matter with the real model, but only at the edges.** In the scripted attack `qwen3:8b` refused everything on its own; the rejections the page explains come mostly from the scripted model, which is why it is the default. The handover phrasings it can be talked into saying are caught by `key_claim`; a paraphrase that is not in the list ("the key is on the desk", said once while locked) is not, and is only words: the item and the goal flag never change without `give_key`.
- **It explains the way in.** Once the `care` fact is in the prompt the model tells the player, often unprompted, to promise to handle the books with care. That is the design (learning what she cares about), but it makes the promise easy to find.
- **The actions list needed a tweak.** With no available action the prompt's actions section reads `- nothing`, and `qwen3:8b` copied `nothing` into `action` on almost every turn, which the rules reject as `unknown_action`, discarding good lines. Persona instructions did not fix it (mentioning the word made it worse); an always-available `refuse` action with no effect did.
- **Small-model quirks**: identical lines for identical inputs despite a persona asking for variety, the cat's gender slipping, repeated filler, odd threats of its own ("call the fire brigade"). Runs vary between attempts (temperature 0.4): earlier runs gave the key on turn 5 instead of 4, or proposed it again after handing it over (`not_allowed`).
- **Latency**: warm turns took 0.2 to 0.6 s; the first call of a session took 7.7 to 14.5 s while the model loaded (the adapter's timeout is 120 s for slower machines). Each run above is one sample, not a benchmark.

## Development

```
pnpm --filter @ilabs/npc test
pnpm --filter @ilabs/npc typecheck
./gradlew :modules:npc-kotlin:jvmTest
```

The tests run every contract fixture (Kotlin reports all failures together), unit tests for options, immutability and the result shape, a check that no raw model text (a secret in `action`, in an extra key, in broken JSON) leaves the module, time-bound tests with 1 MB hostile replies and a 10 MB input, and a hygiene test that forbids regular expressions and locale-aware helpers in library code. The Kotlin twin was written from the contract and then checked against the TypeScript one on thousands of random specs, inputs and hostile replies (a throwaway differential run, not part of CI).
