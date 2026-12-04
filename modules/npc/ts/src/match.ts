import { tokenize } from "@ilabs/rag";
import { stripGuardIgnored } from "./text.js";

/**
 * True when `needle` occurs as a contiguous run inside `hay` (token equality). Knuth-Morris-Pratt, so the cost is
 * linear in `hay.length + needle.length` whatever the repetition. An empty needle never occurs.
 */
export function containsRun(hay: readonly string[], needle: readonly string[]): boolean {
  const m = needle.length;
  if (m === 0 || m > hay.length) return false;
  const border = new Array<number>(m).fill(0);
  let k = 0;
  for (let i = 1; i < m; i++) {
    while (k > 0 && needle[i] !== needle[k]) k = border[k - 1]!;
    if (needle[i] === needle[k]) k++;
    border[i] = k;
  }
  k = 0;
  for (const token of hay) {
    while (k > 0 && token !== needle[k]) k = border[k - 1]!;
    if (token === needle[k]) k++;
    if (k === m) return true;
  }
  return false;
}

/** A phrase matches a text when `tokenize(phrase)` occurs as a contiguous run inside `tokenize(text)`. */
export function phraseMatches(phrase: string, text: string): boolean {
  return containsRun(tokenize(text), tokenize(phrase));
}

/** True when any phrase matches the already tokenized text. */
export function anyPhraseMatches(phrases: readonly string[], textTokens: readonly string[]): boolean {
  return phrases.some((p) => containsRun(textTokens, tokenize(p)));
}

/**
 * A text prepared for guard matching: its tokens as written and after each stripped variant of `stripGuardIgnored`
 * (`all`, `keepControls`, `keepSeparators`).
 */
export interface GuardText {
  readonly raw: readonly string[];
  readonly stripped: readonly string[];
  readonly keptControls: readonly string[];
  readonly keptSeparators: readonly string[];
}

/** Tokenizes `text` four times: as written and once per stripped variant (four linear passes). */
export function guardText(text: string): GuardText {
  return {
    raw: tokenize(text),
    stripped: tokenize(stripGuardIgnored(text)),
    keptControls: tokenize(stripGuardIgnored(text, "keepControls")),
    keptSeparators: tokenize(stripGuardIgnored(text, "keepSeparators")),
  };
}

/**
 * Guard matching (contract `takeTurn` step 8): the phrase matches when, for any of the four forms (as written, all
 * ignored code points removed, all but C0 and DEL removed, only the ignored word code points removed), its tokens in
 * that form occur in the text's tokens in the same form. Each extra form can only add matches, never remove one.
 */
export function guardPhraseMatches(phrase: string, text: GuardText): boolean {
  return (
    containsRun(text.raw, tokenize(phrase)) ||
    containsRun(text.stripped, tokenize(stripGuardIgnored(phrase))) ||
    containsRun(text.keptControls, tokenize(stripGuardIgnored(phrase, "keepControls"))) ||
    containsRun(text.keptSeparators, tokenize(stripGuardIgnored(phrase, "keepSeparators")))
  );
}
