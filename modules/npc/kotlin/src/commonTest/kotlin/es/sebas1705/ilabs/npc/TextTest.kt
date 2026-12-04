package es.sebas1705.ilabs.npc

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TextTest {
    /** The pinned list of the contract (takeTurn step 8), written out again so a change to GUARD_IGNORED is noticed. */
    private val pinned = listOf(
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

    private fun cp(c: Int): String =
        if (c < 0x10000) c.toChar().toString() else {
            val v = c - 0x10000
            charArrayOf((0xD800 + (v shr 10)).toChar(), (0xDC00 + (v and 0x3FF)).toChar()).concatToString()
        }

    @Test
    fun theIgnoredListIsThePinnedOne() {
        assertEquals(pinned, GUARD_IGNORED)
    }

    @Test
    fun stripRemovesBothEndsOfEveryRangeAndKeepsTheirNeighbours() {
        val ends = pinned.joinToString("") { cp(it.first) + cp(it.last) }
        assertEquals("abc", stripGuardIgnored("a${ends}b${ends}c"))
        val neighbours = pinned.flatMap { listOf(it.first - 1, it.last + 1) }.filter { n -> pinned.none { n in it } }
        assertTrue(0x0000 in neighbours)
        val kept = neighbours.joinToString("") { cp(it) } + "\t\n\r" + cp(0xD800) + "x" + cp(0xDC00)
        assertEquals(kept, stripGuardIgnored(kept))
    }

    @Test
    fun stripRemovesExactlyThePinnedCodePointsAstralOnesIncluded() {
        val ignored = "\u00AD\u034F\u0300\u036F\u061C\u115F\u1160\u17B4\u17B5\u180B\u180F\u200B\u200F\u202A\u202E\u2060\u206F" +
            "\u3164\uFE00\uFE0F\uFEFF\uFFA0\uDB40\uDC00\uDB43\uDFFF"
        assertEquals("abc", stripGuardIgnored("a${ignored}b${ignored}c"))
        // neighbours of the older ranges, an astral code point past the tag block, a lone surrogate and U+0000 are kept
        val kept = "¬®˿Ͱ؛؝ᅞᅡឳា᠊᠐\u200A‐\u2029\u202F\u205F⁰" +
            "ㅣㅥ﷿︐\uFEFE\uFF00ﾟﾡ\uDB44\uDC00\uDB3F\uDFFF\uD800x\u0000\uDC00"
        assertEquals(kept, stripGuardIgnored(kept))
    }

    @Test
    fun theSeparatorListIsExactlyTheIgnoredCodePointsThatTokenizeSplitsOn() {
        val separators = pinned.flatMap { r -> r.filter { es.sebas1705.ilabs.rag.tokenize("a${cp(it)}b").size == 2 } }
        assertEquals(separators, GUARD_IGNORED_SEPARATORS.flatMap { it.toList() })
    }

    @Test
    fun theKeepingVariantsRemoveOnlyTheirShareOfTheIgnoredCodePoints() {
        val s = "a\u0001b\u007Fc\u0085d\u00ADe\u200Bf\u0301g\uFEFFh${cp(0xE0041)}i"
        assertEquals("abcdefghi", stripGuardIgnored(s, GuardStrip.ALL))
        assertEquals("a\u0001b\u007Fcdefghi", stripGuardIgnored(s, GuardStrip.KEEP_CONTROLS))
        assertEquals("a\u0001b\u007Fcd\u00ADe\u200Bfghi", stripGuardIgnored(s, GuardStrip.KEEP_SEPARATORS))
    }

    @Test
    fun trimRemovesOnlyJsonWhitespace() {
        assertEquals("a b", trimJson(" \t\r\na b\n "))
        assertEquals("\u00A0a\u2003", trimJson("\u00A0a\u2003"))
        assertTrue(isBlank(" \t\r\n"))
        assertTrue(isBlank(""))
        assertFalse(isBlank("\u00A0"))
    }

    @Test
    fun codePointsStopAfterTheLimit() {
        assertEquals(2, codePointsUpTo("😀😀", 10))
        assertEquals(3, codePointsUpTo("\uDE00\uD83Dx", 10))
        assertEquals(6, codePointsUpTo("a".repeat(1000), 5))
    }

    @Test
    fun idsAreAsciiOnly() {
        for (ok in listOf("a", "give_key", "a-1", "x".repeat(40), "none", "null", "3")) assertTrue(isIdName(ok), ok)
        for (bad in listOf("", "A", "a b", "x".repeat(41), "ñ", "a.b", "İ", "kK")) assertFalse(isIdName(bad), bad)
    }

    @Test
    fun matchingIsTokenRunsWithFolding() {
        assertTrue(phraseMatches("muchas gracias señora", "¡¡MUCHAS GRACIAS, SEÑORA!!"))
        assertTrue(phraseMatches("señora", "Buenas, senora."))
        assertFalse(phraseMatches("favor", "favores"))
        assertFalse(phraseMatches("thank you", "thank them, not you"))
        assertFalse(phraseMatches("...", "..."))
        assertFalse(phraseMatches("a", ""))
        assertTrue(phraseMatches("a a b", "a a a a b"))
    }
}
