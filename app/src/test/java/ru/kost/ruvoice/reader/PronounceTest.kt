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
        var e = emptyList<ParaEdit>()
        fun put(p: Pronounce, say: String) { e = e - p.here(e).toSet() + p.edit(say) }
        put(first, "З+амок"); put(second, second.stressed(3)); put(first, first.stressed(3))
        assertEquals(2, e.size)
        fun read(p: Para, edits: List<ParaEdit>) = TtsTexts.build(p, 0, doc, false, edits, "", "", "").text
        assertEquals("Зам+ок на горе, зам+ок у реки.", read(a, e)); assertEquals("Замок.", read(b, e))
    }

    /** Мягкий перенос и апостроф книги: слово целое, и строка списка его находит. */
    @Test fun softHyphenAndApostrophe() {
        val p = at("Старый за\u00ADмок на горе.", "\u00ADмок"); assertEquals("замок", p.word)
        fun read(p: Pronounce, l: String) = Replacements.parse(listOf(l)).apply(TtsTexts.build(p.para, 0, doc(p.para), false, emptyList(), "", "", "").text)
        assertEquals("Старый зам+ок на горе.", read(p, p.line(Pronounce.Scope.PAIR, p.stressed(3)).second))
        val d = at("Вошел Д\u2019Артаньян и сел.", "Артаньян"); assertEquals("Д'Артаньян", d.word)
        val (kind, line) = d.line(Pronounce.Scope.ALL, d.stressed(8))
        assertEquals("ударения слово с апострофом не найдут", Dicts.Kind.REPLACE, kind)
        assertEquals("Вошел Д\u2019Артань+ян и сел.", read(d, line))
        assertEquals("Вошел дартаньян и сел.", read(d, "д'артаньян = дартаньян"))
    }

    /** Перенос или ударение отдельно, между пробелами, - не слово: ключ вышел бы пустым. */
    @Test fun markWithoutLetterIsNoWord() {
        val t = "Старый \u00AD замок \u0301 стоял -\u00AD да."
        assertEquals(listOf("Старый", "замок", "стоял", "да"), Pronounce.WORD.findAll(t).map { it.value }.toList())
        assertNull(Pronounce.wordAt(t, 8))
        val p = at(t, "замок"); assertNull("через ударение без буквы соседа нет", p.pair)
        assertEquals("замок = ", p.line(Pronounce.Scope.PAIR, "").second)
        assertNull("строка без ключа ничего не роняет", PronounceCheck(p, doc(p.para), emptyList(), emptySet(), emptyList(), emptyList()).blocker(Dicts.Kind.REPLACE, " = ", ""))
    }

    /** Сосед в замене остается, как в книге: "США", а не "сша". */
    @Test fun neighbourKeepsCase() {
        val p = at("В армии США служил.", "армии")
        assertEquals("армии сша = войске США", p.line(Pronounce.Scope.PAIR, "войске").second)
        assertEquals("армии сша = США", p.line(Pronounce.Scope.PAIR, "").second)
        assertEquals("армии сша = +армии сша", p.line(Pronounce.Scope.PAIR, "+армии").second)
    }

    private fun doc(p: Para) = BookDoc("t", "a", "ru", listOf(Chapter("", listOf(p))), emptyMap(), null)

    /** [r], [s] - списки по порядку: замены и ударения после "Основного". Как в [ru.kost.ruvoice.DictCache]. */
    private fun blocker(text: String, scope: Pronounce.Scope, say: String = "зам+ок", r: List<Pair<String, List<String>>> = emptyList(),
                        s: List<Pair<String, List<String>>> = emptyList(), user: Set<String> = emptySet(), word: String = "замок", edits: List<ParaEdit> = emptyList()): String? {
        val p = at(text, word); val (kind, line) = p.line(scope, say)
        val lists = if (r.any { it.first == Dicts.MAIN }) r else r.takeWhile { it.first == Dicts.SYSTEM } + (Dicts.MAIN to emptyList()) + r.dropWhile { it.first == Dicts.SYSTEM }
        return PronounceCheck(p, doc(p.para), edits, user, lists, s).blocker(kind, line, say)
    }

    /** Длиннее, позже, с "~" или из самой книги: чужое правило прозвучит вместо новой строки, и ключ его назван. */
    @Test fun blockers() {
        val all = Pronounce.Scope.ALL; val pair = Pronounce.Scope.PAIR; val t = "Щелкнет замок на двери."
        val long = listOf(Dicts.SYSTEM to listOf("щелкнет замок = щелкнет з+амок", "мост = м+ост"))
        assertNull(blocker(t, pair)); assertNull(blocker(t, all)); assertNull(blocker(t, all, "крепость"))
        assertEquals("системная фраза длиннее пары", "щелкнет замок", blocker(t, pair, r = long))
        assertNull("то же чтение", blocker(t, pair, r = listOf(Dicts.SYSTEM to listOf("щелкнет замок = щелкнет зам+ок"))))
        assertNull("свое слово снимает системную фразу", blocker(t, all, r = long))
        assertEquals("из своего списка не снимает", "щелкнет замок", blocker(t, all, r = listOf("Имена" to listOf("щелкнет замок = щелкнет з+амок"))))
        assertEquals("~замок(?= на)", blocker(t, all, r = listOf(Dicts.SYSTEM to listOf("~замок(?= на) = з+амок"))))
        assertEquals("замок", blocker(t, all, "крепость", r = listOf("Поздний" to listOf("замок = изба"))))
        assertEquals("замена раньше ударения", "замок", blocker(t, all, r = listOf(Dicts.MAIN to listOf("замок = крепость"))))
        assertEquals("замок з+амок", blocker(t, all, s = listOf("Поздний" to listOf("замок з+амок"))))
        assertNull("поздний говорит то же", blocker(t, all, s = listOf("Поздний" to listOf("замок зам+ок"))))
        assertEquals("ударение автора", "", blocker("Щелкнет за\u0301мок на двери.", all, word = "за\u0301мок"))
        // правило задевает такое же слово рядом, а это нет
        assertNull(blocker("Замок стоял. Щелкнет замок на двери.", pair, r = long, word = "Замок"))
    }
}
