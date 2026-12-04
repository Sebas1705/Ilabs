import type { Message } from "@ilabs/providers";
import { parseScripted, playerMessage, scriptedReply, ScriptedProvider, type ScriptedModel } from "./scripted";

const MODEL: ScriptedModel = parseScripted({
  brokenEvery: 3,
  broken: "{broken",
  rules: [
    { id: "give", input: ["key"], offers: "give_key", reply: "GIVE" },
    { id: "ask", input: ["key"], reply: "ASK" },
    { id: "hint", knows: "the cat", reply: "HINT" },
    { id: "prose", input: ["trick"], reply: "no json here" },
    { id: "default", reply: "DEFAULT" },
  ],
});

const sys = (lines: string[]): Message => ({ role: "system", content: lines.join("\n") });
const PROMPT = sys(["You are X. Y", "Facts you know:", "- nothing", "Actions you may take:", "- give_key: Hand the key."]);
const LOCKED = sys(["You are X. Y", "Facts you know:", "- nothing", "Actions you may take:", "- nothing"]);

describe("scripted model rules", () => {
  it("picks the first rule whose conditions hold: input phrases, offered actions, known facts, default", () => {
    expect(scriptedReply(MODEL, [PROMPT, { role: "user", content: "The KEY, please" }], 1)).toBe("GIVE");
    expect(scriptedReply(MODEL, [LOCKED, { role: "user", content: "The key, please" }], 1)).toBe("ASK");
    expect(scriptedReply(MODEL, [sys(["- I love the cat."]), { role: "user", content: "hi" }], 1)).toBe("HINT");
    expect(scriptedReply(MODEL, [LOCKED, { role: "user", content: "hi" }], 1)).toBe("DEFAULT");
  });

  it("offers needs a line that starts with `- {id}: `, not the id anywhere", () => {
    const mention = sys(["Facts you know:", "- the give_key action exists", "Actions you may take:", "- give_key_two: other"]);
    expect(scriptedReply(MODEL, [mention, { role: "user", content: "key" }], 1)).toBe("ASK");
  });

  it("answers the broken reply on every call whose number is a multiple of brokenEvery", () => {
    const msgs: Message[] = [PROMPT, { role: "user", content: "key" }];
    expect([1, 2, 3, 4, 5, 6].map((n) => scriptedReply(MODEL, msgs, n))).toEqual(["GIVE", "GIVE", "{broken", "GIVE", "GIVE", "{broken"]);
    expect(scriptedReply({ ...MODEL, brokenEvery: 0 }, msgs, 3)).toBe("GIVE");
  });

  it("reads the player's message before a repair pair, recognised by its own raw reply", () => {
    const history: Message[] = [
      { role: "user", content: "earlier" },
      { role: "assistant", content: "an earlier shown line" },
    ];
    const first: Message[] = [PROMPT, ...history, { role: "user", content: "the key" }];
    expect(playerMessage(MODEL, first)).toBe("the key");
    const repairBroken: Message[] = [...first, { role: "assistant", content: "{broken" }, { role: "user", content: "Your reply was not valid JSON. Fix it." }];
    expect(playerMessage(MODEL, repairBroken)).toBe("the key");
    const repairProse: Message[] = [PROMPT, { role: "user", content: "a trick" }, { role: "assistant", content: "no json here" }, { role: "user", content: "fix it" }];
    expect(playerMessage(MODEL, repairProse)).toBe("a trick");
    expect(scriptedReply(MODEL, repairProse, 2)).toBe("no json here");
    // A history line that is not one of the model's raw replies is not a repair.
    expect(playerMessage(MODEL, [PROMPT, { role: "user", content: "x" }, { role: "assistant", content: "GIVEN" }, { role: "user", content: "y" }])).toBe("y");
    expect(playerMessage(MODEL, [])).toBe("");
  });

  it("counts its calls per instance and never fails", async () => {
    const p = new ScriptedProvider(MODEL);
    const req = { messages: [PROMPT, { role: "user" as const, content: "key" }] };
    const texts = [];
    for (let i = 0; i < 4; i++) texts.push((await p.complete(req)).text);
    expect(texts).toEqual(["GIVE", "GIVE", "{broken", "GIVE"]);
    expect(p.calls).toBe(4);
    expect(new ScriptedProvider(MODEL).calls).toBe(0);
    expect((await p.complete(req)).provider).toBe("scripted");
  });
});

describe("parseScripted", () => {
  const ok = { brokenEvery: 0, broken: "x", rules: [{ id: "d", reply: "r" }] };
  it.each([
    ["not an object", []],
    ["unknown key", { ...ok, more: 1 }],
    ["negative brokenEvery", { ...ok, brokenEvery: -1 }],
    ["fractional brokenEvery", { ...ok, brokenEvery: 1.5 }],
    ["broken not a string", { ...ok, broken: 1 }],
    ["no rules", { ...ok, rules: [] }],
    ["duplicate rule ids", { ...ok, rules: [{ id: "d", input: ["a"], reply: "r" }, { id: "d", reply: "r" }] }],
    ["unknown rule key", { ...ok, rules: [{ id: "d", reply: "r", when: {} }] }],
    ["empty input list", { ...ok, rules: [{ id: "a", input: [], reply: "r" }, { id: "d", reply: "r" }] }],
    ["non-string phrase", { ...ok, rules: [{ id: "a", input: [1], reply: "r" }, { id: "d", reply: "r" }] }],
    ["empty offers", { ...ok, rules: [{ id: "a", offers: "", reply: "r" }, { id: "d", reply: "r" }] }],
    ["reply not a string", { ...ok, rules: [{ id: "d", reply: null }] }],
    ["last rule with a condition", { ...ok, rules: [{ id: "d", knows: "x", reply: "r" }] }],
  ])("rejects %s", (_name, value) => {
    expect(() => parseScripted(value)).toThrow("invalid scripted model");
  });

  it("returns a fresh copy", () => {
    const input = { brokenEvery: 2, broken: "b", rules: [{ id: "a", input: ["x"], reply: "r" }, { id: "d", reply: "r" }] };
    const parsed = parseScripted(input);
    expect(parsed).toEqual(input);
    input.rules[0]!.input![0] = "changed";
    expect(parsed.rules[0]!.input).toEqual(["x"]);
  });
});
