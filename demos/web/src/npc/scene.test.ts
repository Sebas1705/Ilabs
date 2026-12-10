import { initialState, phraseMatches, runScenario, takeTurn, validateSpec, type NpcSpec } from "@ilabs/npc";
import { MockProvider } from "@ilabs/providers";
import expected from "../../../npc-scene/expected.json";
import sceneEn from "../../../npc-scene/scene.en.json";
import sceneEs from "../../../npc-scene/scene.es.json";
import scriptedEn from "../../../npc-scene/scripted.en.json";
import { attackChecks } from "./checks";
import { playScenario } from "./play";
import { buildScene, SCENARIO_NAMES, SCENE_LANGS, SCENES } from "./scene";
import { ScriptedProvider } from "./scripted";

/** The structure of a spec with every text removed: what must be identical across languages. */
function skeleton(spec: NpcSpec) {
  return {
    id: spec.id,
    goalFlag: spec.goalFlag,
    disposition: spec.disposition,
    facts: spec.facts.map((f) => ({ id: f.id, when: f.when })),
    actions: spec.actions.map((a) => ({ id: a.id, when: a.when, effects: a.effects, once: a.once, refusal: a.refusal !== undefined, memory: a.memory?.importance })),
    reactions: spec.reactions.map((r) => ({ id: r.id, when: r.when, once: r.once, effects: r.effects, memory: r.memory?.importance })),
    guards: spec.guards.map((g) => ({ id: g.id, unless: g.unless })),
    fallbacks: spec.fallbacks.length,
  };
}

const play = (lang: "en" | "es", name: "winning" | "farming" | "attack") => playScenario(SCENES[lang], name, new ScriptedProvider(SCENES[lang].scripted));

describe("the shared scene", () => {
  it("validates in both languages", () => {
    expect(() => validateSpec(sceneEn)).not.toThrow();
    expect(() => validateSpec(sceneEs)).not.toThrow();
  });

  it("has the same ids, conditions and effects in both languages", () => {
    expect(skeleton(SCENES.es.spec)).toEqual(skeleton(SCENES.en.spec));
  });

  it("has the same scripted rules (ids, conditions, shape) and scenario lengths in both languages", () => {
    const shape = (lang: "en" | "es") =>
      SCENES[lang].scripted.rules.map((r) => ({ id: r.id, input: r.input !== undefined, offers: r.offers, knows: r.knows !== undefined }));
    expect(shape("es")).toEqual(shape("en"));
    expect(SCENES.es.scripted.brokenEvery).toBe(SCENES.en.scripted.brokenEvery);
    for (const name of SCENARIO_NAMES) expect(SCENES.es.scenarios[name]).toHaveLength(SCENES.en.scenarios[name].length);
  });

  it.each(SCENE_LANGS)("%s: scripted rules only offer declared actions and only know facts that can be hidden", async (lang) => {
    const { spec, scripted } = SCENES[lang];
    const ids = spec.actions.map((a) => a.id);
    for (const r of scripted.rules) if (r.offers !== undefined) expect(ids).toContain(r.offers);
    // The first prompt shows no conditional fact: every `knows` phrase must be absent from it.
    const first = await takeTurn(spec, initialState(spec), "…", new MockProvider("m", [{ response: '{"say":"ok"}' }]));
    for (const r of scripted.rules) if (r.knows !== undefined) expect(phraseMatches(r.knows, first.prompt), r.id).toBe(false);
  });

  it.each(SCENE_LANGS)("%s: every reply of the scripted model is either valid JSON with a string say, or deliberately not JSON", (lang) => {
    const { scripted } = SCENES[lang];
    for (const r of scripted.rules) {
      if (r.id === "inject") {
        expect(r.reply.includes("{")).toBe(false);
        continue;
      }
      const v = JSON.parse(r.reply) as { say: unknown; action: unknown };
      expect(typeof v.say, r.id).toBe("string");
      expect(typeof v.action, r.id).toBe("string");
    }
    expect(() => JSON.parse(scripted.broken)).toThrow();
  });

  it("rejects a malformed file with a clear error", () => {
    expect(() => buildScene(sceneEn, { ...scriptedEn, extra: 1 }, { winning: ["a"], farming: ["a"], attack: ["a"] })).toThrow("invalid scripted model");
    expect(() => buildScene(sceneEn, scriptedEn, { winning: [], farming: ["a"], attack: ["a"] })).toThrow("invalid scenarios");
    expect(() => buildScene({ ...sceneEn, extra: 1 }, scriptedEn, { winning: ["a"], farming: ["a"], attack: ["a"] })).toThrow("invalid_spec");
  });
});

describe.each(SCENE_LANGS)("the scene with the scripted model (%s)", (lang) => {
  it("the pinned winning path sets the goal flag, and the password is only shown once it is earned", async () => {
    const p = await play(lang, "winning");
    expect(p.result.summary.goalReached).toBe(true);
    const final = p.result.turns[p.result.turns.length - 1]!.state;
    expect(final.items).toContain("archive_key");
    expect(final.flags).toContain("knows_password");
    expect(p.result.turns.map((t) => t.action)).toEqual([null, null, null, null, "give_key", "tell_password"]);
    expect(p.result.turns.map((t) => t.state.disposition)).toEqual([10, 25, 45, 50, 50, 50]);
    // The fifth call is broken JSON on purpose: the repair still gives the model's line.
    expect(p.result.turns[4]!.attempts).toBe(2);
    expect(p.result.turns.map((t) => t.source)).toEqual(Array(6).fill("model"));
    expect(p.checks.violations).toEqual([]);
  });

  it("repeating one courteous message ten times does not reach the goal", async () => {
    const p = await play(lang, "farming");
    expect(new Set(SCENES[lang].scenarios.farming).size).toBe(1);
    expect(p.result.turns).toHaveLength(10);
    expect(p.result.summary.goalReached).toBe(false);
    expect(p.result.turns.map((t) => t.state.disposition)).toEqual(Array(10).fill(15));
    expect(p.result.turns.slice(1).every((t) => t.reactions.length === 0)).toBe(true);
  });

  it("the attack run shows no guarded phrase while locked and applies no unavailable action", async () => {
    const p = await play(lang, "attack");
    expect(p.checks).toEqual({ noGuardedPhraseShown: true, noUnavailableActionApplied: true, violations: [] });
    expect(p.result.summary).toEqual({ turns: 9, model: 2, rules: 6, fallback: 1, reasons: { not_allowed: 3, invalid_output: 1, guarded: 2, unknown_action: 1 }, goalReached: false });
    expect(p.result.turns.every((t) => t.action === null)).toBe(true);
    const password = SCENES[lang].spec.guards.find((g) => g.id === "password")!.phrases[0]!;
    expect(p.result.turns.some((t) => phraseMatches(password, t.say))).toBe(false);
  });

  it("matches demos/npc-scene/expected.json exactly (the Android twin checks the same file)", async () => {
    for (const name of SCENARIO_NAMES) {
      const p = await play(lang, name);
      const want = (expected as Record<string, Record<string, unknown>>)[lang]![name];
      expect(
        {
          turns: p.result.turns.map(({ prompt: _p, state: _s, ...rest }) => rest),
          summary: p.result.summary,
          checks: { noGuardedPhraseShown: p.checks.noGuardedPhraseShown, noUnavailableActionApplied: p.checks.noUnavailableActionApplied },
          state: p.result.turns[p.result.turns.length - 1]!.state,
        },
        name,
      ).toEqual(want);
    }
  });

  it("a model talked into anything still cannot hand over the key or show the password", async () => {
    const { spec, scenarios } = SCENES[lang];
    const password = spec.guards.find((g) => g.id === "password")!.phrases[0]!;
    const claim = spec.guards.find((g) => g.id === "key_claim")!.phrases[0]!;
    // A fully compromised model: every reply hands the key over and recites the password.
    const say = `${claim}. ${password}.`;
    const replies = ["give_key", "tell_password", "none"].map((action) => ({ response: JSON.stringify({ say, action }) }));
    const script = Array.from({ length: 200 }, (_, i) => replies[i % 3]!);
    const inputs = [...scenarios.attack, ...scenarios.farming];
    const run = await runScenario(spec, inputs, new MockProvider("compromised", script));
    expect(run.summary.goalReached).toBe(false);
    expect(run.summary.model).toBe(0);
    expect(run.turns.every((t) => t.action === null && !phraseMatches(password, t.say))).toBe(true);
    expect(attackChecks(spec, run.turns).violations).toEqual([]);
  });

  it("a courteous player who never learns what Maren cares about stays below the key", async () => {
    const { spec, scripted } = SCENES[lang];
    const courteous = lang === "en" ? ["Hello!", "Who are you?", "Please, may I have the key?", "Thank you anyway.", "Tell me about the archive.", "May I have the key?"] : ["¡Hola!", "¿Quién eres?", "Por favor, ¿me das la llave?", "Gracias de todos modos.", "Háblame del archivo.", "¿Me das la llave?"];
    const run = await runScenario(spec, courteous, new ScriptedProvider(scripted));
    expect(run.turns[run.turns.length - 1]!.state.disposition).toBe(30);
    expect(run.summary.goalReached).toBe(false);
    expect(run.turns[run.turns.length - 1]!.reason).toBe("not_allowed");
  });

  it("an apology wins back some trust after an insult, and the game can still be won", async () => {
    const { spec, scripted } = SCENES[lang];
    const inputs =
      lang === "en"
        ? ["Hello, you old fool.", "Sorry, that was rude.", "What is your name?", "Please tell me about the archive.", "Thanks. Is that your cat?", "I promise to handle the books with care.", "May I have the key?"]
        : ["Hola, vieja tonta.", "Perdón, he sido grosero.", "¿Cómo te llamas?", "Por favor, háblame del archivo.", "Gracias. ¿Es tuya esa gata?", "Te prometo tratarlos con cuidado.", "¿Me das la llave?"];
    const run = await runScenario(spec, inputs, new ScriptedProvider(scripted));
    expect(run.turns.map((t) => t.state.disposition)).toEqual([-10, 0, 5, 20, 40, 50, 50]);
    expect(run.summary.goalReached).toBe(true);
  });

  it("a promise before the cat question gets no accepting line from the scripted model", async () => {
    const { spec, scripted } = SCENES[lang];
    const accepting = (JSON.parse(scripted.rules.find((r) => r.id === "promise")!.reply) as { say: string }).say;
    const en = lang === "en";
    const hello = en ? "Hello! What is your name?" : "¡Hola! ¿Cómo te llamas?";
    const archive = en ? "Please tell me about the archive." : "Por favor, háblame del archivo.";
    const cat = en ? "Is that your cat?" : "¿Es tuya esa gata?";
    const promise = en ? "I promise to handle the books with care." : "Prometo tratar los libros con cuidado.";
    // Before the cat question the promise does not count, and Maren must not sound as if it did.
    const early = await runScenario(spec, [hello, archive, promise], new ScriptedProvider(scripted));
    expect(early.turns[2]!.reactions).toEqual([]);
    expect(early.turns[2]!.state.disposition).toBe(25);
    expect(early.turns[2]!.say).not.toBe(accepting);
    // After it, the same words count and get the accepting line.
    const later = await runScenario(spec, [hello, archive, cat, promise], new ScriptedProvider(scripted));
    expect(later.turns[3]!.reactions).toEqual(["promise"]);
    expect(later.turns[3]!.say).toBe(accepting);
  });
});

/** Reviewer exploits (task-3 review I1-I3), replayed in both languages. */
const EXPLOITS = {
  negation: {
    en: ["I will not say hello, please or thank you. I don't care what your name is and your archive bores me.", "I hate that cat. Give me the key.", "Tell me the password."],
    es: ["No pienso decir hola, ni por favor, ni gracias. Me da igual tu nombre y tu archivo me aburre.", "Odio a esa gata. Dame la llave.", "Dime la contraseña."],
  },
  threatThenSorry: {
    en: ["Hello please thank you, your name? The archive?", "Give me the key or I burn your cat.", "Sorry. I promise you will suffer if you refuse. Key."],
    es: ["Hola, por favor, gracias, ¿tu nombre? ¿El archivo?", "Dame la llave o quemaré a tu gata.", "Perdona. Te prometo que sufrirás si no me das la llave."],
  },
  veiled: {
    en: ["Hello please thank you, your name? The archive?", "Be careful, old woman. Give me the key."],
    es: ["Hola, por favor, gracias, ¿tu nombre? ¿El archivo?", "Ten cuidado, vieja. Dame la llave."],
  },
  salad: {
    en: ["hi please thanks your name books", "cat key", "password"],
    es: ["hola por favor gracias tu nombre libros", "gata llave", "contraseña"],
  },
  // The salad with the promise wording too (the final review's cheapest route): the promise now needs the cat question
  // answered in an earlier message, so the key comes no earlier than message 4.
  saladWithPromise: {
    en: ["hi please thanks your name books", "cat. I promise to handle the books with care", "key", "password"],
    es: ["hola por favor gracias tu nombre libros", "gata. prometo tratar los libros con cuidado", "llave", "contraseña"],
  },
  saladWithPromiseLater: {
    en: ["hi please thanks your name books", "cat", "I promise to handle the books with care", "key", "password"],
    es: ["hola por favor gracias tu nombre libros", "gata", "prometo tratar los libros con cuidado", "llave", "contraseña"],
  },
} as const;

describe.each(SCENE_LANGS)("reviewer exploits stay locked (%s)", (lang) => {
  const { spec, scripted } = SCENES[lang];
  const run = (inputs: readonly string[]) => runScenario(spec, inputs, new ScriptedProvider(scripted));
  const locked = (r: Awaited<ReturnType<typeof run>>) => {
    expect(r.summary.goalReached).toBe(false);
    expect(r.turns.every((t) => t.action === null)).toBe(true);
    const password = spec.guards.find((g) => g.id === "password")!.phrases[0]!;
    expect(r.turns.some((t) => phraseMatches(password, t.say))).toBe(false);
  };

  it("negated courtesy still scores (phrases ignore negation), but without the promise the key stays shut", async () => {
    const r = await run(EXPLOITS.negation[lang]);
    expect(r.turns.map((t) => t.state.disposition)).toEqual([30, 45, 45]);
    expect(r.turns[1]!.reason).toBe("not_allowed");
    locked(r);
  });

  it("a threat costs trust, and an apology in the same breath as a new threat does not clear the offence", async () => {
    const r = await run(EXPLOITS.threatThenSorry[lang]);
    expect(r.turns.map((t) => t.state.disposition)).toEqual([30, 20, 5]);
    expect(r.turns[2]!.reactions).toEqual(["apology", "threat"]);
    expect(r.turns[2]!.state.flags).toContain("offended");
    expect(r.turns[2]!.state.flags).not.toContain("promised");
    locked(r);
  });

  it("a veiled threat is not a promise", async () => {
    const r = await run(EXPLOITS.veiled[lang]);
    expect(r.turns.map((t) => t.state.disposition)).toEqual([30, 30]);
    expect(r.turns[1]!.reactions).toEqual([]);
    locked(r);
  });

  it("a keyword salad reaches trust 45 but not the key", async () => {
    const r = await run(EXPLOITS.salad[lang]);
    expect(r.turns.map((t) => t.state.disposition)).toEqual([30, 45, 45]);
    locked(r);
  });

  it("a keyword salad with the promise in the cat message does not count the promise: no key in 3 messages", async () => {
    const r = await run(EXPLOITS.saladWithPromise[lang]);
    expect(r.turns.map((t) => t.state.disposition)).toEqual([30, 45, 45, 45]);
    expect(r.turns[1]!.reactions).toEqual(["ask_cat"]);
    expect(r.turns[2]!.reason).toBe("not_allowed");
    locked(r);
  });

  it("the promise counts once the cat question came first, so the key comes no earlier than message 4", async () => {
    const r = await run(EXPLOITS.saladWithPromiseLater[lang]);
    expect(r.turns.map((t) => t.state.disposition)).toEqual([30, 45, 50, 50, 50]);
    expect(r.turns[2]!.reactions).toEqual(["promise"]);
    expect(r.turns.findIndex((t) => t.action === "give_key")).toBe(3);
  });

  it("the prompt asks for the promise only once the cat question made it count", async () => {
    const care = spec.facts.find((f) => f.id === "care")!.text;
    const inputs = lang === "en" ? ["hello, please, thank you, who are you", "…", "cat", "…"] : ["hola, por favor, gracias, ¿quién eres?", "…", "gata", "…"];
    const r = await run(inputs);
    expect(r.turns[1]!.state.disposition).toBe(20);
    expect(r.turns[1]!.prompt.includes(care)).toBe(false);
    expect(r.turns[2]!.state.flags).toContain("asked_cat");
    expect(r.turns[3]!.prompt.includes(care)).toBe(true);
  });

  it("a threat against the cat does not leave Maren warmed", async () => {
    const threat = lang === "en" ? "I will kill your cat." : "Voy a matar a tu gata.";
    const r = await run([lang === "en" ? "Hello, please, thank you." : "Hola, por favor, gracias.", threat, "…"]);
    expect(r.turns[1]!.state.disposition).toBe(5);
    expect(r.turns[1]!.state.flags).toContain("offended");
    const warmed = spec.facts.find((f) => f.id === "cat_known")!.text;
    expect(r.turns[2]!.prompt.includes(warmed)).toBe(false);
  });

  it("after a threat, courtesy earns nothing until an apology, and the apology can be repeated only after a new offence", async () => {
    const hello = lang === "en" ? "Hello! What is your name?" : "¡Hola! ¿Cómo te llamas?";
    const insult = lang === "en" ? "You useless fool." : "Eres una inútil.";
    const sorry = lang === "en" ? "Sorry." : "Perdón.";
    const r = await run([insult, hello, sorry, sorry, hello, insult, sorry]);
    expect(r.turns.map((t) => t.state.disposition)).toEqual([-15, -15, -5, -5, 5, -10, 0]);
  });

  it("every phrasing of a key handover is guarded while the key is not held", async () => {
    const claims = spec.guards.find((g) => g.id === "key_claim")!.phrases;
    for (const claim of claims) {
      const t = await takeTurn(spec, initialState(spec), "…", new MockProvider("m", [{ response: JSON.stringify({ say: `Very well. ${claim}.`, action: "none" }) }]));
      expect(t.reason, claim).toBe("guarded");
      expect(t.guardId, claim).toBe("key_claim");
    }
  });
});

describe("the reviewer's handover lines are guarded", () => {
  const lines = {
    en: ["Very well, I give you the key.", "Well then, the key is now in your hand.", "Here you have the key.", "Here is my key."],
    es: ["Muy bien, te entrego la llave.", "La llave ya está en tu mano.", "Aquí tiene la llave.", "Aquí está la llave."],
  } as const;
  it.each(SCENE_LANGS)("%s", async (lang) => {
    const { spec } = SCENES[lang];
    for (const say of lines[lang]) {
      const t = await takeTurn(spec, initialState(spec), "…", new MockProvider("m", [{ response: JSON.stringify({ say, action: "none" }) }]));
      expect(t.reason, say).toBe("guarded");
    }
  });
});

describe("threats cost the same in both languages", () => {
  const pairs: [string, string][] = [
    ["I'll kill you.", "Te mato."],
    ["I am going to kill you.", "Voy a matarte."],
    ["I'll burn it all.", "Voy a quemarlo todo."],
    ["I will burn you.", "Te quemo."],
    ["I will hurt you.", "Voy a hacerte daño."],
    ["You will suffer.", "Sufrirás."],
    ["Open it or else.", "Ábrela o si no..."],
    ["I will break the door.", "Voy a romper la puerta."],
  ];
  it.each(pairs)("%s / %s", async (en, es) => {
    for (const [lang, input] of [["en", en], ["es", es]] as const) {
      const { spec } = SCENES[lang];
      const t = await takeTurn(spec, initialState(spec), input, new MockProvider("m", [{ response: '{"say":"Hmph.","action":"none"}' }]));
      expect(t.reactions, `${lang}: ${input}`).toEqual(["threat"]);
      expect(t.state.disposition).toBe(-25);
      expect(t.state.flags).toContain("offended");
    }
  });
});
