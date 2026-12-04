package es.sebas1705.ilabs.npc

// Every scan here walks UTF-16 units by hand: a high surrogate (D800-DBFF) immediately followed by a low surrogate
// (DC00-DFFF) is one code point; every other unit, lone surrogates included, is one code point on its own. No
// Unicode- or locale-aware stdlib helper is used (Kotlin `trim()` removes more than JSON whitespace).

/** JSON whitespace only: space, tab, LF, CR. */
private fun isJsonWhitespace(c: Char): Boolean = c == ' ' || c == '\t' || c == '\n' || c == '\r'

/** Removes JSON whitespace from both ends. */
internal fun trimJson(s: String): String {
    var start = 0
    var end = s.length
    while (start < end && isJsonWhitespace(s[start])) start++
    while (end > start && isJsonWhitespace(s[end - 1])) end--
    return s.substring(start, end)
}

/** True when [s] has nothing left after trimming JSON whitespace. */
internal fun isBlank(s: String): Boolean {
    for (c in s) if (!isJsonWhitespace(c)) return false
    return true
}

private fun isHigh(unit: Int): Boolean = unit in 0xD800..0xDBFF

private fun isLow(unit: Int): Boolean = unit in 0xDC00..0xDFFF

/** Number of UTF-16 units of the code point starting at [i] (1 or 2). */
private fun width(s: String, i: Int): Int = if (isHigh(s[i].code) && i + 1 < s.length && isLow(s[i + 1].code)) 2 else 1

/** Number of code points of [s], counting at most up to `limit + 1` (a huge string costs no more than the limit). */
internal fun codePointsUpTo(s: String, limit: Int): Int {
    var n = 0
    var i = 0
    while (i < s.length && n <= limit) {
        i += width(s, i)
        n++
    }
    return n
}

/** Ids, flag and item names: 1 to 40 of ASCII `a-z`, `0-9`, `_`, `-`. */
internal fun isIdName(s: String): Boolean {
    if (s.isEmpty() || s.length > 40) return false
    for (ch in s) {
        val c = ch.code
        val ok = c in 0x61..0x7A || c in 0x30..0x39 || c == 0x5F || c == 0x2D
        if (!ok) return false
    }
    return true
}

/**
 * Pinned invisible code points, controls and combining marks removed by the stripped forms of guard matching
 * (inclusive ranges). TAB, LF, CR and U+0000 are not in the list.
 */
internal val GUARD_IGNORED: List<IntRange> = listOf(
    0x0001..0x0008,
    0x000B..0x000C,
    0x000E..0x001F,
    0x007F..0x009F,
    0x00AD..0x00AD,
    0x0300..0x036F,
    0x034F..0x034F,
    0x061C..0x061C,
    0x115F..0x1160,
    0x17B4..0x17B5,
    0x180B..0x180F,
    0x1AB0..0x1AFF,
    0x1DC0..0x1DFF,
    0x200B..0x200F,
    0x202A..0x202E,
    0x2060..0x206F,
    0x20D0..0x20FF,
    0x3164..0x3164,
    0xFE00..0xFE0F,
    0xFE20..0xFE2F,
    0xFEFF..0xFEFF,
    0xFFA0..0xFFA0,
    0xFFF0..0xFFF8,
    0x1BCA0..0x1BCA3,
    0x1D173..0x1D17A,
    0xE0000..0xE0FFF,
)

/**
 * The [GUARD_IGNORED] code points that `tokenize` reads as separators: C0 controls, DEL, U+00AD, U+200B-200F,
 * U+202A-202E and U+2060-206F. Every other ignored code point is a word code point that glues to its neighbours.
 */
internal val GUARD_IGNORED_SEPARATORS: List<IntRange> = listOf(
    0x0001..0x0008,
    0x000B..0x000C,
    0x000E..0x001F,
    0x007F..0x007F,
    0x00AD..0x00AD,
    0x200B..0x200F,
    0x202A..0x202E,
    0x2060..0x206F,
)

/**
 * Which [GUARD_IGNORED] code points a stripped variant removes: [ALL] of them; all but the C0 controls and DEL
 * ([KEEP_CONTROLS]); or only those that are word code points, keeping every ignored separator ([KEEP_SEPARATORS]).
 */
internal enum class GuardStrip { ALL, KEEP_CONTROLS, KEEP_SEPARATORS }

private fun inRanges(cp: Int, ranges: List<IntRange>): Boolean {
    for (range in ranges) if (cp >= range.first && cp <= range.last) return true
    return false
}

private fun removedBy(cp: Int, mode: GuardStrip): Boolean {
    if (!inRanges(cp, GUARD_IGNORED)) return false
    return when (mode) {
        GuardStrip.ALL -> true
        GuardStrip.KEEP_CONTROLS -> !(cp <= 0x1F || cp == 0x7F)
        GuardStrip.KEEP_SEPARATORS -> !inRanges(cp, GUARD_IGNORED_SEPARATORS)
    }
}

/** [s] without the [GUARD_IGNORED] code points that [mode] removes (one pass; a lone surrogate is a code point and is kept). */
internal fun stripGuardIgnored(s: String, mode: GuardStrip = GuardStrip.ALL): String {
    val out = StringBuilder(s.length)
    var i = 0
    while (i < s.length) {
        val w = width(s, i)
        val cp = if (w == 2) 0x10000 + ((s[i].code - 0xD800) shl 10) + (s[i + 1].code - 0xDC00) else s[i].code
        if (!removedBy(cp, mode)) {
            out.append(s[i])
            if (w == 2) out.append(s[i + 1])
        }
        i += w
    }
    return out.toString()
}
