package ru.kost.ruvoice

import org.junit.Assert.*
import org.junit.Test

class DictLinesTest {
    @Test fun parseStressRoundTrip() {
        assertEquals("творог" to "твор+ог", DictLines.parseStress("творог твор+ог"))
    }

    @Test fun parseStressSameAsSplitBySpaces() {
        // разбор без Regex — ровно как прежний split(Regex("\\s+")): NBSP не пробел, табуляция — пробел
        fun old(line: String): Pair<String, String>? {
            val t = line.trim()
            if (t.isEmpty() || t.startsWith("#")) return null
            val p = t.split(Regex("\\s+")); return if (p.size < 2) null else p[0] to p[1]
        }
        val lines = listOf("а б", "а\tб в", "а б", "а \u000B\u000Cб", "одно", " # не коммент", "а  б в", "\tа\t\tб\t") +
            java.io.File(TestData.root(), "app/src/main/assets/dicts/stress/Системный.txt").readLines()
        for (l in lines) assertEquals(l, old(l), DictLines.parseStress(l))
    }

    @Test fun parseStressTrimsExtraSpaces() {
        assertEquals("творог" to "твор+ог", DictLines.parseStress("   творог    твор+ог   "))
    }

    @Test fun parseStressSkipsBlankAndComments() {
        assertNull(DictLines.parseStress(""))
        assertNull(DictLines.parseStress("   "))
        assertNull(DictLines.parseStress("# коммент"))
    }

    @Test fun parseStressSkipsBrokenLine() {
        assertNull(DictLines.parseStress("однослово"))
    }

    @Test fun formatStressLowercasesAndInsertsPlus() {
        assertEquals("творог твор+ог", DictLines.formatStress("Творог", 4))
        assertEquals("замок з+амок", DictLines.formatStress("ЗАМОК", 1))
    }

    @Test fun vowelPositionsFindsBothO() {
        assertEquals(listOf(2, 4), DictLines.vowelPositions("творог"))
    }

    @Test fun vowelPositionsEmptyWhenNoVowels() {
        assertEquals(emptyList<Int>(), DictLines.vowelPositions("ткрст"))
    }

    @Test fun accentDisplayInsertsCombiningAcute() {
        assertEquals("творо́г", DictLines.accentDisplay("твор+ог"))
    }

    @Test fun accentDisplayPlusAtStart() {
        assertEquals("о́к", DictLines.accentDisplay("+ок"))
    }

    @Test fun accentDisplayNoPlusReturnsAsIs() {
        assertEquals("творог", DictLines.accentDisplay("творог"))
    }

    @Test fun accentDisplayStripsFurtherPluses() {
        // такого в норме быть не должно (одно ударение на слово), но лишние «+» не должны
        // всплывать в отображаемом тексте как есть
        assertEquals("тво́рог", DictLines.accentDisplay("тв+ор+ог"))
    }

    @Test fun parseReplaceLiteral() {
        assertEquals(Triple("т.е.", "то есть", false), DictLines.parseReplace("т.е. = то есть"))
    }

    @Test fun parseReplaceRegex() {
        assertEquals(
            Triple("(\\d+)\\s*км", "$1 километров", true),
            DictLines.parseReplace("""~(\d+)\s*км = $1 километров""")
        )
    }

    @Test fun parseReplaceEmptyValue() {
        assertEquals(Triple("[1]", "", false), DictLines.parseReplace("[1] ="))
    }

    @Test fun parseReplaceSkipsBlankCommentsAndNoEquals() {
        assertNull(DictLines.parseReplace(""))
        assertNull(DictLines.parseReplace("# коммент"))
        assertNull(DictLines.parseReplace("без равенства"))
    }

    @Test fun formatReplaceRoundTrip() {
        assertEquals("т.е. = то есть", DictLines.formatReplace("т.е.", "то есть", false))
        assertEquals(
            """~(\d+)\s*км = $1 километров""",
            DictLines.formatReplace("""(\d+)\s*км""", "$1 километров", true)
        )
        // « = » внутри ключа строку не разрезает: что записали, то и прочли
        for ((key, text) in listOf("a = b" to "a = b", "a = = b" to "a = = b", """\Qa = b\E""" to "a = b", """\Qa. = = b\E = c""" to "a. = = b = c", "x[ = ]y" to "x=y", "(?<= = )z" to null)) {
            val (k, value, regex) = DictLines.parseReplace(DictLines.formatReplace(key, "c = d", true))!!
            assertTrue(regex); assertEquals(key, "c = d", value); assertEquals(key, "", DictLines.parseReplace(DictLines.formatReplace(key, "", true))!!.second); if (text != null) assertTrue(k, Regex(k).matches(text)) else assertEquals("a = !", Regex(k).replace("a = z", "!"))
        }
        // пустая замена и знак в самом конце ключа
        for (key in listOf("""\s+(?=,)""", """(?<=\d)\s(?=\d)""", "a=b", "a =", """\Qa =\E""")) for (value in listOf("", "икс равно")) for (line in DictLines.formatReplace(key, value, true).let { listOf(it, it.trim()) }) {
            val (k, v, regex) = DictLines.parseReplace(line)!!
            assertTrue(regex); assertEquals(line, value, v); assertEquals(line, Regex(key).replace("1 2 , a = a=b", "!"), Regex(k).replace("1 2 , a = a=b", "!"))
        }
    }

    @Test fun wordRangeAtFindsWordUnderCursorAndSticksLeftOnBoundary() {
        assertEquals(7 until 13, DictLines.wordRangeAt("старый з+амок", 9))
        assertEquals(0 until 6, DictLines.wordRangeAt("старый замок", 6))
        assertEquals(null, DictLines.wordRangeAt("{pause:300} слово", 3))
        assertEquals(null, DictLines.wordRangeAt("", 0))
        // белорусские «і», «ў» — буквы слова, и заглавные тоже
        assertEquals(5 until 10, DictLines.wordRangeAt("мова ўс+ім", 7))
        assertEquals(0 until 4, DictLines.wordRangeAt("Іван", 2))
    }

    @Test fun setWordStressMovesPlusAndClears() {
        assertEquals("старый за+мок", DictLines.setWordStress("старый з+амок", 7 until 13, 2))
        assertEquals("старый замок", DictLines.setWordStress("старый з+амок", 7 until 13, null))
        assertEquals("прогр+амм*", DictLines.setWordStress("программ*", 0 until 8, 5))
    }

    // «молоко»: три одинаковые «о» — чипы различаются номером слога
    @Test fun syllableOfSameVowels() {
        assertEquals(Triple(1, 3, 'о'), DictLines.syllable("молоко", 1))
        assertEquals(Triple(2, 3, 'о'), DictLines.syllable("молоко", 3))
        assertEquals(Triple(3, 3, 'о'), DictLines.syllable("Молоко", 5))
        assertEquals(Triple(1, 1, 'ё'), DictLines.syllable("Ёж", 0))
    }

    /** Открыли строку и сохранили как есть: "ё" и второе ударение на месте. */
    @Test fun untouchedLineStays() {
        assertEquals("еще ещ+ё", DictLines.formatStress("еще", 2, "еще ещ+ё"))
        assertEquals("северо-запад с+еверо-з+апад", DictLines.formatStress("северо-запад", 1, "северо-запад с+еверо-з+апад"))
        assertEquals("сменили ударение - \"ё\" осталась", "еще +ещё", DictLines.formatStress("еще", 0, "еще ещ+ё"))
        assertEquals("сменили слово", "замки замк+и", DictLines.formatStress("замки", 4, "замок з+амок"))
        assertEquals("замок зам+ок", DictLines.formatStress("замок", 3, null))
        assertEquals(listOf(1, 2), DictLines.vowelPositions("моє")); assertEquals(listOf(0, 2), DictLines.vowelPositions("їжа"))
    }

    /** Звездочка: внутри слова и вместо выделенного слова - целиком, рядом со словом - припиской; из замены уходит то же слово. */
    @Test fun starMask() {
        val key = "у старой каракатицы"
        assertEquals(Triple("у * каракатицы", 3, "старой"), DictLines.star(key, 5, 5)); assertEquals(Triple("у * каракатицы", 3, "старой"), DictLines.star(key, 2, 8))
        assertEquals(Triple("прочита*", 8, null), DictLines.star("прочита", 7, 7)); assertEquals(Triple("*ходить", 1, null), DictLines.star("ходить", 0, 0))
        assertEquals(Triple("прочи*", 6, null), DictLines.star("прочитал", 5, 8)); assertEquals(Triple("*", 1, null), DictLines.star("", 0, 0))
        val value = DictLines.starWord("у ст+арой карак+атицы", key, 2, "старой"); assertEquals("у * карак+атицы", value); assertEquals("у неё", DictLines.starWord("у неё", key, 2, "старой"))
        val two = "замок замок"
        assertEquals("з+амок *", DictLines.starWord("з+амок зам+ок", two, 6, "замок")); assertEquals("* зам+ок", DictLines.starWord("з+амок зам+ок", two, 0, "замок"))
        assertEquals("зам+ок", DictLines.starWord("зам+ок", two, 6, "замок"))
        val r = ru.kost.ruvoice.text.Replacements.parse(listOf(DictLines.formatReplace("у * каракатицы", value, false)))
        assertEquals("жил у моей карак+атицы", r.apply("жил у моей каракатицы")); assertEquals("у каракатицы", r.apply("у каракатицы"))
    }

    /** Ключ с "#" не становится комментарием. */
    @Test fun hashKey() {
        val line = DictLines.formatReplace("#тег", "хештег", false)
        assertEquals("##тег", DictLines.parseReplace(line)!!.first); assertEquals(line, DictLines.formatReplace("##тег", "хештег", false))
        assertEquals("тут хештег", ru.kost.ruvoice.text.Replacements.parse(listOf(line)).apply("тут #тег"))
    }
}
