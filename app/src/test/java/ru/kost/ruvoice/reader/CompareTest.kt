package ru.kost.ruvoice.reader

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import ru.kost.ruvoice.DictCache
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.Lists
import ru.kost.ruvoice.TestData
import ru.kost.ruvoice.book.*
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.TtsTexts
import ru.kost.ruvoice.text.Replacements
import ru.kost.ruvoice.text.Rules
import ru.kost.ruvoice.text.StressModels
import java.io.File

class CompareTest {
    @get:Rule val tmp = TemporaryFolder()
    private var runs = 0
    /** Ударение на первую гласную. */
    private val models = object : StressModels {
        override fun accentor(words: List<String>) = Pair(Array(words.size) { FloatArray(10).also { it[0] = 1f } }, Array(words.size) { FloatArray(7) }).also { runs++ }
        override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size) { 0.9f }.also { runs++ }
    }
    private fun why(l: Lists) = Why(d, models, l.dict, l.replacements, Rules())
    private fun why(vararg replace: String, dict: Map<String, String> = emptyMap()) = why(Lists(dict, Replacements.parse(replace.toList())))
    private fun tts(t: String, edits: List<ParaEdit> = emptyList()) = Para(ParaKind.TEXT, t, emptyList(), emptyList(), 0).let { p ->
        TtsTexts.build(p, 0, BookDoc("", "", "ru", listOf(Chapter("", listOf(p))), emptyMap(), null), false, edits, "", "", "") }
    private fun Change.on(t: String) = t.substring(from, to)
    private fun pairs(l: List<Change>) = l.map { it.was.text to it.now.text }

    /** Новая строка дает вход старой: видно, что прозвучит на самом деле, а не что в ней написано. */
    @Test fun cascade() {
        val t = "Мы вошли. Старый замок на горе."; val old = "~крепость = форт"
        val c = Compare.para(why(old), why(old, "старый замок = крепость"), tts(t)).single()
        assertTrue(c.now.toString(), "ф+орт" in c.now.text && "креп" !in c.now.toString()); assertEquals("Старый замок", c.on(t))
        // и обратно: более длинная строка оставляет без дела короткую
        val b = Compare.para(why("замок = дворец"), why("замок = дворец", "старый замок = старый з+амок"), tts(t)).single()
        assertEquals("дв+орец" to "з+амок", b.was.text to b.now.text); assertEquals("замок", b.on(t))
        // удалить строку - то же сравнение в другую сторону
        assertEquals(pairs(listOf(b)).map { it.second to it.first }, pairs(Compare.para(why("замок = дворец", "старый замок = старый з+амок"), why("замок = дворец"), tts(t))))
    }

    @Test fun sameTextNoChange() {
        for (t in listOf("Старый замок на горе.", "", "***", "Глава 5. 12 кг?")) assertEquals(emptyList<Change>(), Compare.para(why("мост = м+ост"), why("река = рек+а"), tts(t)))
        runs = 0; Compare.para(why("кот = к+от"), why("пёс = п+ёс"), tts("Старый замок на горе.")); assertEquals("моделей не звали", 0, runs)
    }

    /** Пауза и выделение слов не меняют, но слышны. */
    @Test fun marksCount() {
        val t = "Он подошёл и сказал правду."
        assertEquals("*ск+азал*", Compare.para(why(), why("сказал = *сказал*"), tts(t)).single().now.text)
        assertTrue(Compare.para(why(), why("подошёл = подошёл{pause:700}"), tts(t)).single().now.text.endsWith("{pause:700}"))
        assertEquals("убрали слово", "", Compare.para(why(), why("правду = "), tts(t)).single().now.text.trim('.', ' '))
    }

    /** Ударение меняется только там, где слово есть; абзац без него моделям не показан. */
    @Test fun stressByKeys() {
        val a = why(); val b = why(dict = mapOf("берег" to "бер+ег")); val keys = setOf("берег")
        val t = "Берег был пуст. Мы шли вдоль реки. Вот берег, вот берега."
        val l = Compare.para(a, b, tts(t), keys = keys)
        assertEquals(listOf("Берег", "берег"), l.map { it.on(t).trim(',') }); assertTrue(pairs(l).toString(), l.all { "бер+ег" in it.now.text })
        runs = 0; assertEquals(emptyList<Change>(), Compare.para(a, b, tts("Мы шли вдоль реки. Берега круты."), keys = keys)); assertEquals(0, runs)
        assertEquals("растяжка", 1, Compare.para(a, why(dict = mapOf("камил" to "кам+ил")), tts("Кааамил!"), keys = setOf("камил")).size)
    }

    @Test fun edits() {
        val t = "Старый замок на горе."
        val c = Compare.para(why(), why(), tts(t), tts(t, listOf(ParaEdit(0, 7, 12, "зам+ок", "замок")))).firstOrNull()
        if (c != null) assertEquals("замок", c.on(t))
        assertEquals("з+амок", Compare.para(why("замок = зам+ок"), why("замок = зам+ок"), tts(t), tts(t, listOf(ParaEdit(0, 7, 12, "з+амок", "замок")))).single().now.text)
    }

    @Test fun examplesDifferFirst() {
        fun c(w: String, n: String) = Change(0, 1, Said("", w, ""), Said("", n, ""))
        val all = listOf(c("а", "б"), c("а", "б"), c("а", "б"), c("в", "г"), c("д", "е"))
        assertEquals(listOf(0, 1, 3, 4), Compare.examples(all.withIndex().toList(), 4) { it.value }.map { it.index })
        assertEquals(5, Compare.examples(all, 9) { it }.size)
        assertEquals(listOf(1..1 to 1..2, 3..3 to IntRange(4, 3)), Compare.hunks(listOf("а", "б", "в", "г"), listOf("а", "x", "y", "в")))
    }

    /** Список на копии: файл и чтение прежние, а слитое - такое, каким станет после записи. */
    @Test fun triedIsWhatSaveGives() {
        fun file(k: Dicts.Kind, n: String, t: String) = Dicts.file(tmp.root, k, n).apply { parentFile!!.mkdirs(); writeText(t) }
        val sys = file(Dicts.Kind.REPLACE, Dicts.SYSTEM, "на замок = на зам+ок\nсын = с+ын\n"); val mine = file(Dicts.Kind.REPLACE, Dicts.MAIN, "кот = к+от\n")
        val base = file(Dicts.Kind.STRESS, Dicts.SYSTEM, "замок зам+ок\nберег б+ерег\n"); val own = file(Dicts.Kind.STRESS, Dicts.MAIN, "берег бер+ег\nмука м+ука\nмука мук+а\n"); val late = file(Dicts.Kind.STRESS, "Я", "сын сы+н\n")
        val stress = listOf(base, own, late); val replace = listOf(sys, mine); val at = File(tmp.root, "tried")
        for (text in listOf("берег бер+ег\nмука мук+а\nзамок з+амок\n", "", "мука мук+а\nберег бер+ег\nмука м+ука", "сын с+ын\n", own.readText())) {
            val dict = DictCache.stress(stress); val now = DictCache.replacements(replace, stress = stress); val was = own.readText()
            val l = DictCache.tried(stress, replace, own, text, dict, at)
            assertSame(dict, DictCache.stress(stress)); assertSame(now, DictCache.replacements(replace, stress = stress)); assertEquals(was, own.readText()); assertEquals("каталог чист", 0, at.listFiles()!!.size)
            // та же длина в ту же миллисекунду - для кеша тот же файл
            own.writeText(text + "\n"); own.setLastModified(own.lastModified() + 5000); val real = DictCache.stress(stress); val r = DictCache.replacements(replace, stress = stress)
            for (w in listOf("берег", "мука", "замок", "сын", "кот")) { assertEquals("$text: $w", real[w], l.dict[w]); assertEquals(w in real, w in l.dict); if (real[w] != dict[w]) assertTrue(w in l.keys) }
            for (t in listOf("дверь на замок", "сын и кот")) assertEquals(r.apply(t), l.replacements.apply(t))
            own.writeText(was)
        }
        val dict = DictCache.stress(stress)
        val l = DictCache.tried(stress, replace, mine, "кот = кошка\n", dict, at, split = true); assertSame(dict, l.dict); assertEquals("кошка", l.replacements.apply("кот"))
        assertEquals("своя замена", "кошка", l.own.apply("кот")); assertEquals("в системных ее нет", "кот", l.system!!.apply("кот"))
    }

    /** Свое ударение сильнее системной фразы: правка вкладки "Ударения" меняет и замены. */
    @Test fun stressSilencesSystemPhrase() {
        val sys = Dicts.file(tmp.root, Dicts.Kind.REPLACE, Dicts.SYSTEM).apply { parentFile!!.mkdirs(); writeText("на замок = на зам+ок\n") }
        val own = Dicts.file(tmp.root, Dicts.Kind.STRESS, Dicts.MAIN).apply { parentFile!!.mkdirs(); writeText("") }
        val l = DictCache.tried(listOf(own), listOf(sys), own, "замок з+амок\n", emptyMap(), File(tmp.root, "tried"))
        val c = Compare.para(why(Lists(emptyMap(), Replacements.parse(sys.readLines()))), why(l), tts("Дверь на замок."), keys = l.keys).single()
        assertTrue(c.now.toString(), "з+амок" in c.now.text)
    }

    private companion object { val d by lazy { TestData.data() } }
}
