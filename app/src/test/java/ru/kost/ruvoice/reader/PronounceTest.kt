package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Test
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.book.*
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.TtsTexts
import ru.kost.ruvoice.text.Replacements

class PronounceTest {
    private fun para(t: String, start: Int = 0) = Para(ParaKind.TEXT, t, emptyList(), emptyList(), start)
    private fun at(t: String, word: String) = Pronounce(para(t), Pronounce.wordAt(t, t.indexOf(word))!!)

    @Test fun wordUnderFinger() {
        val t = "Кто-то снял старый за\u0301мок."
        assertEquals("Кто-то", at(t, "то ").word)
        assertEquals("замок", at(t, "мок").word)
        assertEquals("конец слова тоже слово", "снял", t.substring(Pronounce.wordAt(t, t.indexOf(" старый"))!!))
        assertNull(Pronounce.wordAt("Да  ... нет", 5))
    }

    /** Соседнее слово только через пробел или запятую: дальше уже другое предложение. */
    @Test fun neighbour() {
        assertEquals("замок на", at("Старый Замок на горе.", "Замок").pair)
        assertEquals("замок, что", at("Старый замок,  что на горе.", "замок").pair)
        assertEquals("старый замок", at("Он видел старый замок. На горе.", "замок").pair)
        assertNull(at("Гора. Замок. Река.", "Замок").pair)
    }

    @Test fun lines() {
        val p = at("Старый Замок на горе.", "Замок"); val s = p.stressed(3)
        assertEquals(Dicts.Kind.STRESS to "замок зам+ок", p.line(Pronounce.Scope.ALL, s))
        assertEquals(Dicts.Kind.REPLACE to "замок на = зам+ок на", p.line(Pronounce.Scope.PAIR, s))
        assertEquals(Dicts.Kind.REPLACE to "замок = крепость", p.line(Pronounce.Scope.ALL, "крепость"))
        assertEquals(Dicts.Kind.REPLACE to "замок = ", p.line(Pronounce.Scope.ALL, ""))
        assertEquals("ё - уже не ударение", Dicts.Kind.REPLACE, at("Все ушли", "Все").line(Pronounce.Scope.ALL, "вс+ё").first)
        fun read(l: String, t: String) = Replacements.parse(listOf(l)).apply(t)
        assertEquals("Старый Зам+ок на горе, замок у реки.", read(p.line(Pronounce.Scope.PAIR, s).second, "Старый Замок на горе, замок у реки."))
        assertEquals("Старый на горе.", read(p.line(Pronounce.Scope.PAIR, "").second, "Старый Замок на горе."))
        assertEquals("Старый на горе.", read(p.line(Pronounce.Scope.ALL, "").second, "Старый Замок на горе."))
    }

    /** Правка места: соседние целы, прежняя на том же слове заменена, в другом абзаце то же слово читается как было. */
    @Test fun editOfPlace() {
        val a = para("Замок на горе, замок у реки.", 100); val b = para("Замок.", 200)
        val doc = BookDoc("t", "a", "ru", listOf(Chapter("", listOf(a, b))), emptyMap(), null)
        val first = Pronounce(a, 0..4); val second = Pronounce(a, 15..19)
        var e = Pronounce.with(emptyList(), first.edit("З+амок"))
        e = Pronounce.with(e, second.edit(second.stressed(3))); e = Pronounce.with(e, first.edit(first.stressed(3)))
        assertEquals(2, e.size)
        fun read(p: Para, edits: List<ParaEdit>) = TtsTexts.build(p, 0, doc, false, edits, "", "", "").text
        assertEquals("Зам+ок на горе, зам+ок у реки.", read(a, e)); assertEquals("Замок.", read(b, e))
    }

    @Test fun blockers() {
        val main = Dicts.MAIN to listOf("дом д+ом"); val none = listOf(Dicts.MAIN to emptyList<String>())
        fun b(kind: Dicts.Kind, line: String, s: List<Pair<String, List<String>>> = listOf(main), r: List<Pair<String, List<String>>> = none) = Pronounce.blocker(kind, line, s, r)
        assertNull(b(Dicts.Kind.STRESS, "замок зам+ок"))
        assertEquals("Поздний", b(Dicts.Kind.STRESS, "замок зам+ок", listOf(main, "Поздний" to listOf("Замок з+амок"))))
        assertNull("то же самое", b(Dicts.Kind.STRESS, "замок зам+ок", listOf(main, "Поздний" to listOf("замок зам+ок"))))
        assertNull("ранний уступает", b(Dicts.Kind.STRESS, "замок зам+ок", listOf("Имена" to listOf("замок з+амок"), main)))
        assertEquals("замена раньше ударения", Dicts.MAIN, b(Dicts.Kind.STRESS, "замок зам+ок", r = listOf(Dicts.MAIN to listOf("замок = крепость"))))
        assertEquals("Поздний", b(Dicts.Kind.REPLACE, "замок = дом", r = none + ("Поздний" to listOf("замок = изба"))))
    }
}
