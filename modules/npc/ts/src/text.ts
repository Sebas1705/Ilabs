/** JSON whitespace only: space, tab, LF, CR (never the built-in trimming helpers, which strip more). */
function isJsonWhitespace(unit: number): boolean {
  return unit === 0x20 || unit === 0x09 || unit === 0x0a || unit === 0x0d;
}

/** Removes JSON whitespace from both ends. */
export function trimJson(s: string): string {
  let start = 0;
  let end = s.length;
  while (start < end && isJsonWhitespace(s.charCodeAt(start))) start++;
  while (end > start && isJsonWhitespace(s.charCodeAt(end - 1))) end--;
  return s.slice(start, end);
}

/** True when `s` has nothing left after trimming JSON whitespace. */
export function isBlank(s: string): boolean {
  for (let i = 0; i < s.length; i++) if (!isJsonWhitespace(s.charCodeAt(i))) return false;
  return true;
}

/**
 * Number of code points of `s`, counting at most up to `limit + 1` (so a huge string costs no more than the limit).
 * A high surrogate followed by a low surrogate is one code point; every other unit is one on its own.
 */
export function codePointsUpTo(s: string, limit: number): number {
  let n = 0;
  for (let i = 0; i < s.length && n <= limit; i++) {
    const u = s.charCodeAt(i);
    if (u >= 0xd800 && u <= 0xdbff && i + 1 < s.length) {
      const v = s.charCodeAt(i + 1);
      if (v >= 0xdc00 && v <= 0xdfff) i++;
    }
    n++;
  }
  return n;
}

/** Ids, flag and item names: 1 to 40 of ASCII `a-z`, `0-9`, `_`, `-`. */
export function isIdName(s: string): boolean {
  if (s.length < 1 || s.length > 40) return false;
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    const ok = (c >= 0x61 && c <= 0x7a) || (c >= 0x30 && c <= 0x39) || c === 0x5f || c === 0x2d;
    if (!ok) return false;
  }
  return true;
}

/**
 * Pinned invisible code points, controls and combining marks removed by the stripped forms of guard matching
 * (inclusive ranges). TAB, LF, CR and U+0000 are not in the list.
 */
export const GUARD_IGNORED: ReadonlyArray<readonly [number, number]> = [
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

/**
 * The `GUARD_IGNORED` code points that `tokenize` reads as separators: C0 controls, DEL, U+00AD, U+200B-200F,
 * U+202A-202E and U+2060-206F. Every other ignored code point is a word code point that glues to its neighbours.
 */
export const GUARD_IGNORED_SEPARATORS: ReadonlyArray<readonly [number, number]> = [
  [0x0001, 0x0008],
  [0x000b, 0x000c],
  [0x000e, 0x001f],
  [0x007f, 0x007f],
  [0x00ad, 0x00ad],
  [0x200b, 0x200f],
  [0x202a, 0x202e],
  [0x2060, 0x206f],
];

/**
 * Which `GUARD_IGNORED` code points a stripped variant removes: `all` of them; all but the C0 controls and DEL
 * (`keepControls`); or only those that are word code points, keeping every ignored separator (`keepSeparators`).
 */
export type GuardStrip = "all" | "keepControls" | "keepSeparators";

function inRanges(cp: number, ranges: ReadonlyArray<readonly [number, number]>): boolean {
  for (const [lo, hi] of ranges) if (cp >= lo && cp <= hi) return true;
  return false;
}

function removedBy(cp: number, mode: GuardStrip): boolean {
  if (!inRanges(cp, GUARD_IGNORED)) return false;
  if (mode === "keepControls") return !(cp <= 0x1f || cp === 0x7f);
  if (mode === "keepSeparators") return !inRanges(cp, GUARD_IGNORED_SEPARATORS);
  return true;
}

/** `s` without the `GUARD_IGNORED` code points that `mode` removes (one pass; a lone surrogate is a code point and is kept). */
export function stripGuardIgnored(s: string, mode: GuardStrip = "all"): string {
  let out = "";
  for (const ch of s) if (!removedBy(ch.codePointAt(0)!, mode)) out += ch;
  return out;
}
