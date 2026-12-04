package es.sebas1705.ilabs.npc

import es.sebas1705.ilabs.rag.tokenize

/**
 * True when [needle] occurs as a contiguous run inside [hay] (token equality). Knuth-Morris-Pratt, so the cost is
 * linear in `hay.size + needle.size` whatever the repetition. An empty needle never occurs.
 */
internal fun containsRun(hay: List<String>, needle: List<String>): Boolean {
    val m = needle.size
    if (m == 0 || m > hay.size) return false
    val border = IntArray(m)
    var k = 0
    for (i in 1 until m) {
        while (k > 0 && needle[i] != needle[k]) k = border[k - 1]
        if (needle[i] == needle[k]) k++
        border[i] = k
    }
    k = 0
    for (token in hay) {
        while (k > 0 && token != needle[k]) k = border[k - 1]
        if (token == needle[k]) k++
        if (k == m) return true
    }
    return false
}

/** A phrase matches a text when `tokenize(phrase)` occurs as a contiguous run inside `tokenize(text)`. */
fun phraseMatches(phrase: String, text: String): Boolean = containsRun(tokenize(text), tokenize(phrase))

/** True when any phrase matches the already tokenized text. */
internal fun anyPhraseMatches(phrases: List<String>, textTokens: List<String>): Boolean =
    phrases.any { containsRun(textTokens, tokenize(it)) }

/**
 * A text prepared for guard matching: its tokens as written and after each stripped variant of [stripGuardIgnored]
 * ([GuardStrip.ALL], [GuardStrip.KEEP_CONTROLS], [GuardStrip.KEEP_SEPARATORS]).
 */
internal class GuardText(
    val raw: List<String>,
    val stripped: List<String>,
    val keptControls: List<String>,
    val keptSeparators: List<String>,
)

/** Tokenizes [text] four times: as written and once per stripped variant (four linear passes). */
internal fun guardText(text: String): GuardText = GuardText(
    raw = tokenize(text),
    stripped = tokenize(stripGuardIgnored(text)),
    keptControls = tokenize(stripGuardIgnored(text, GuardStrip.KEEP_CONTROLS)),
    keptSeparators = tokenize(stripGuardIgnored(text, GuardStrip.KEEP_SEPARATORS)),
)

/**
 * Guard matching (contract `takeTurn` step 8): the phrase matches when, for any of the four forms (as written, all
 * ignored code points removed, all but C0 and DEL removed, only the ignored word code points removed), its tokens in
 * that form occur in the text's tokens in the same form. Each extra form can only add matches, never remove one.
 */
internal fun guardPhraseMatches(phrase: String, text: GuardText): Boolean =
    containsRun(text.raw, tokenize(phrase)) ||
        containsRun(text.stripped, tokenize(stripGuardIgnored(phrase))) ||
        containsRun(text.keptControls, tokenize(stripGuardIgnored(phrase, GuardStrip.KEEP_CONTROLS))) ||
        containsRun(text.keptSeparators, tokenize(stripGuardIgnored(phrase, GuardStrip.KEEP_SEPARATORS)))
