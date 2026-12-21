package ru.kost.ruvoice.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.TestData
import java.io.File

/** Словарь бесспорной «ё» (assets/eyo_safe.txt) и его место в Stress.accentorPass. */
class YoDictTest {
    private val d = TestData.data()
    private val yo = File(TestData.root(), "app/src/main/assets/eyo_safe.txt").bufferedReader().useLines { YoDict(it) }

    /** Ударение на первую гласную, «ё» модель не ставит никогда — всё, что с «ё», пришло из словаря. */
    private val firstVowel = object : StressModels {
        override fun accentor(words: List<String>) = Pair(
            Array(words.size) { FloatArray(10).also { it[0] = 1f } },
            Array(words.size) { FloatArray(7).also { it[0] = 0f } })
        override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size) { 0.9f }
    }

    @Test fun formatAsInEyo() {
        assertTrue(yo.size > 100_000)
        assertEquals("ёжик", yo.restore("ежик"))
        assertEquals("Ёжик", yo.restore("Ежик"))          // строчное слово подходит и с заглавной
        assertEquals("зелёного", yo.restore("зеленого"))   // «зелён(ый|ого|…)» — формы в скобках
        assertNull(yo.restore("ЕЖИК"))                     // капс — не наш случай
        assertNull(yo.restore("все"))                      // спорные слова в safe.txt не входят
        assertNull(yo.restore("небо"))
        assertNull(yo.restore("Аксенову"))                 // «_аксёнову» — только строчными
        assertEquals("аксёнову", yo.restore("аксенову"))
        assertNull(yo.restore("киев"))                     // «-киёв» в yo_drop.txt: город Ки́ев (жалоба 06.10.2026)
    }

    @Test fun dropFixes() {  // tools/yo_drop.txt
        assertNull(yo.restore("Поддев"))                   // деепричастие от «поддеть»
        assertEquals("поддёвкой", yo.restore("поддевкой"))
        assertEquals("поддёвом", yo.restore("поддевом"))
        assertNull(yo.restore("черчу"))
        assertNull(yo.restore("Колесников"))               // фамилия — только строчными
        assertEquals("колёсников", yo.restore("колесников"))
        assertEquals("Колёсника", yo.restore("Колесника"))
        assertNull(yo.restore("родней"))                   // омограф: сравнит. «родной»
        assertEquals("роднёю", yo.restore("роднею"))
        assertNull(yo.restore("мощен"))
        assertEquals("мощёная", yo.restore("мощеная"))
    }

    @Test fun accentorPassUsesDict() {
        val s = Stress(d, firstVowel, yo = yo)
        assertEquals("+ёжик ш+ёл", s.apply("ежик шел"))           // «ё» из словаря, ударение на неё
        assertEquals("+ёлки-п+алки", s.apply("елки-палки"))         // часть через дефис ищется без дефиса
        assertEquals("м+ама", s.apply("мама"))                     // не словарное — как было
        assertEquals("+ежик", Stress(d, firstVowel, yo = yo, rules = Rules(off = setOf("yo"))).apply("ежик"))
        // слово из пользовательского словаря словарь «ё» не трогает: иначе пользовательская запись не найдётся
        assertEquals("еж+ик", Stress(d, firstVowel, mapOf("ежик" to "еж+ик"), yo = yo).apply("ежик"))
        // слово уже с ударением из фразы/текста — не трогаем
        assertEquals("еж+ик", s.apply("еж+ик"))
    }

    /** Правило yo_text: «ё» только из текста (жалоба 21.12.2026). */
    @Test fun yoTextKeepsAuthorE() {
        assertEquals("все знают вс+ё", YoDict.keepTextYo("вс+ё знают вс+ё", "Все знают всё"))   // по порядку, не по набору слов
        assertEquals("Бедра", YoDict.keepTextYo("Б+ёдра", "Бедра"))                           // регистр свой, «+» снят
        assertEquals("четырёх", YoDict.keepTextYo("четырёх", "4"))                             // слову без пары верим
        assertEquals("ос+ёл и осел", YoDict.keepTextYo("ос+ёл и ос+ёл", "осёл и осел"))

        // акцентор ставит «ё» на первую «е» и ударение туда же
        val yoModel = object : StressModels {
            override fun accentor(words: List<String>) = Pair(Array(words.size) { FloatArray(10).also { it[0] = 1f } },
                Array(words.size) { FloatArray(7).also { it[1] = 1f } })
            override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size)
        }
        val strict = Rules().with("yo_text", true)
        assertEquals("+ёлка", Stress(d, yoModel, yo = yo).apply("елка"))
        assertEquals("+елка", Stress(d, yoModel, yo = yo, rules = strict).apply("елка"))
        assertEquals("+ежик", Stress(d, firstVowel, yo = yo, rules = strict).apply("ежик"))       // словарь eyo молчит
        assertEquals("+ёжик", Stress(d, firstVowel, yo = yo, rules = strict).apply("ёжик"))       // своя «ё» автора остаётся
        assertEquals("узна+ёт", Stress(d, firstVowel).apply("узнает"))
        assertEquals("+узнает", Stress(d, firstVowel, rules = strict).apply("узнает"))            // ударение заново, без «ё»

        // системная фраза «бедра в крови = б+ёдра в крови» — тоже назад, в книге «е»
        val repl = ru.kost.ruvoice.DictCache.replacements(listOf(File(TestData.root(), "app/src/main/assets/dicts/replace/Системный.txt")))
        assertEquals("б+ёдра в крови", ru.kost.ruvoice.Pipeline.plan("бедра в крови", d, 0, 0, repl).single().text)
        assertEquals("бедра в крови", ru.kost.ruvoice.Pipeline.plan("бедра в крови", d, 0, 0, repl, strict).single().text)
        assertEquals("бёдра в крови", ru.kost.ruvoice.Pipeline.plan("бёдра в крови", d, 0, 0, repl, strict).single().text)
    }
}
