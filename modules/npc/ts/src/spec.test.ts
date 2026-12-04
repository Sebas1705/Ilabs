import { describe, expect, it } from "vitest";
import { NpcError } from "./errors.js";
import { phraseMatches } from "./match.js";
import { validateSpec } from "./spec.js";
import { tokenize } from "@ilabs/rag";
import { GUARD_IGNORED, GUARD_IGNORED_SEPARATORS, stripGuardIgnored } from "./text.js";
import { initialState } from "./turn.js";

const MIN = {
  id: "guard",
  name: "Bo",
  persona: "A quiet gate guard.",
  disposition: { start: -5, min: -10, max: 10 },
  facts: [],
  actions: [],
  reactions: [],
  guards: [],
  fallbacks: ["Bo shrugs."],
};

describe("validateSpec", () => {
  it("returns an equal copy that shares nothing with the input", () => {
    const input = structuredClone(MIN);
    const spec = validateSpec(input);
    expect(spec).toStrictEqual(MIN);
    expect(spec).not.toBe(input);
    expect(spec.fallbacks).not.toBe(input.fallbacks);
    expect(spec.disposition).not.toBe(input.disposition);
    expect(input).toStrictEqual(MIN);
  });

  it("normalises -0 to 0 and keeps integral values", () => {
    const spec = validateSpec({ ...structuredClone(MIN), disposition: { start: -0, min: -10, max: 2.0 } });
    expect(Object.is(spec.disposition.start, 0)).toBe(true);
    expect(spec.disposition.max).toBe(2);
  });

  it("errors are NpcError(invalid_spec) with the pinned prefix", () => {
    const err = (() => {
      try {
        validateSpec({ ...structuredClone(MIN), extra: 1 });
      } catch (e) {
        return e;
      }
      return undefined;
    })();
    expect(err).toBeInstanceOf(NpcError);
    expect(err).toBeInstanceOf(Error);
    expect((err as NpcError).kind).toBe("invalid_spec");
    expect((err as NpcError).message.startsWith("invalid_spec: ")).toBe(true);
  });

  it("rejects values JSON cannot carry", () => {
    for (const bad of [
      { ...structuredClone(MIN), disposition: { start: Number.NaN, min: -10, max: 10 } },
      { ...structuredClone(MIN), disposition: { start: 0, min: Number.NEGATIVE_INFINITY, max: 10 } },
      { ...structuredClone(MIN), goalFlag: undefined },
      { ...structuredClone(MIN), name: new String("Bo") },
      Object.assign(Object.create({ inherited: 1 }), structuredClone(MIN)),
    ]) {
      expect(() => validateSpec(bad)).toThrow(NpcError);
    }
  });

  it("validates quickly even at every cap", () => {
    const spec = {
      ...structuredClone(MIN),
      reactions: Array.from({ length: 32 }, (_, i) => ({ id: `r${i}`, phrases: Array.from({ length: 16 }, () => "ñ ".repeat(40)) })),
      guards: Array.from({ length: 32 }, (_, i) => ({ id: `g${i}`, phrases: Array.from({ length: 16 }, () => "z ".repeat(40)), unless: {} })),
      fallbacks: Array.from({ length: 8 }, () => "y ".repeat(200)),
    };
    const t0 = performance.now();
    validateSpec(spec);
    expect(performance.now() - t0).toBeLessThan(1000);
  });
});

describe("initialState", () => {
  it("starts at turn 0 with the start disposition and empty lists", () => {
    expect(initialState(validateSpec(MIN))).toStrictEqual({
      turn: 0,
      disposition: -5,
      flags: [],
      items: [],
      memories: [],
      history: [],
      used: [],
      usedReactions: [],
    });
  });
});

describe("phraseMatches", () => {
  it("is linear on long texts with repeated prefixes", () => {
    const text = "a ".repeat(200_000) + "b";
    const phrase = "a ".repeat(39) + "b";
    const t0 = performance.now();
    expect(phraseMatches(phrase, text)).toBe(true);
    expect(phraseMatches("a ".repeat(39) + "c", text)).toBe(false);
    expect(performance.now() - t0).toBeLessThan(1000);
  });

  it("a long phrase against a long text stays linear", () => {
    const text = "a ".repeat(100_000);
    const phrase = "a ".repeat(50_000) + "b";
    const t0 = performance.now();
    expect(phraseMatches(phrase, text)).toBe(false);
    expect(performance.now() - t0).toBeLessThan(1000);
  });
});

describe("stripGuardIgnored", () => {
  /** The pinned list of the contract (takeTurn step 8), written out again so a change to GUARD_IGNORED is noticed. */
  const PINNED: Array<[number, number]> = [
    [0x0001, 0x0008],
    [0x000b, 0x000c],
    [0x000e, 0x001f],
    [0x007f, 0x009f],
    [0x00ad, 0x00ad],
    [0x0300, 0x036f],
    [0x034f, 0x034f],
    [0x061c, 0x061c],
    [0x115f, 0x1160],
    [0x17b4, 0x17b5],
    [0x180b, 0x180f],
    [0x1ab0, 0x1aff],
    [0x1dc0, 0x1dff],
    [0x200b, 0x200f],
    [0x202a, 0x202e],
    [0x2060, 0x206f],
    [0x20d0, 0x20ff],
    [0x3164, 0x3164],
    [0xfe00, 0xfe0f],
    [0xfe20, 0xfe2f],
    [0xfeff, 0xfeff],
    [0xffa0, 0xffa0],
    [0xfff0, 0xfff8],
    [0x1bca0, 0x1bca3],
    [0x1d173, 0x1d17a],
    [0xe0000, 0xe0fff],
  ];
  const inPinned = (cp: number): boolean => PINNED.some(([lo, hi]) => cp >= lo && cp <= hi);

  it("is the pinned list", () => {
    expect(GUARD_IGNORED.map(([lo, hi]) => [lo, hi])).toEqual(PINNED);
  });

  it("removes both ends of every range, astral ones included", () => {
    const ignored = PINNED.map(([lo, hi]) => String.fromCodePoint(lo, hi)).join("");
    expect(stripGuardIgnored(`a${ignored}b${ignored}c`)).toBe("abc");
  });

  it("keeps the neighbours of every range, TAB, LF, CR, U+0000 and lone surrogates", () => {
    const neighbours = PINNED.flatMap(([lo, hi]) => [lo - 1, hi + 1]).filter((cp) => !inPinned(cp));
    expect(neighbours).toContain(0x0000);
    const kept = String.fromCodePoint(...neighbours) + "\t\n\r\ud800x\udc00";
    expect(stripGuardIgnored(kept)).toBe(kept);
  });

  it("lists as separators exactly the ignored code points that tokenize splits on", () => {
    const separators: number[] = [];
    for (const [lo, hi] of PINNED)
      for (let cp = lo; cp <= hi; cp++) if (tokenize(`a${String.fromCodePoint(cp)}b`).length === 2) separators.push(cp);
    const listed: number[] = [];
    for (const [lo, hi] of GUARD_IGNORED_SEPARATORS) for (let cp = lo; cp <= hi; cp++) listed.push(cp);
    expect(listed).toEqual(separators);
  });

  it("keepControls removes all but C0 and DEL; keepSeparators removes only the ignored word code points", () => {
    const tag = String.fromCodePoint(0xe0041);
    const s = `a\u0001b\u007fc\u0085d\u00ADe\u200Bf\u0301g\uFEFFh${tag}i`;
    expect(stripGuardIgnored(s, "all")).toBe("abcdefghi");
    expect(stripGuardIgnored(s, "keepControls")).toBe("a\u0001b\u007fcdefghi");
    expect(stripGuardIgnored(s, "keepSeparators")).toBe("a\u0001b\u007fcd\u00ADe\u200Bfghi");
  });

  it("is linear on a long string", () => {
    const s = "a\u200b".repeat(500_000);
    const t0 = performance.now();
    expect(stripGuardIgnored(s)).toHaveLength(500_000);
    expect(performance.now() - t0).toBeLessThan(1000);
  });
});
