package ru.kost.ruvoice

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AuditTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun namesAreCapitalizedWordsNotAtSentenceStart() {
        val a = Audit(tmp.root)
        val raw = "Хагрид кивнул. — Пойдём, — сказал Хагрид Гарри и повёл его в Косой переулок. «Ага», — буркнул Рон. Москва спала."
        val accented = "хагр+ид кивн+ул. пойд+ём, сказ+ал хагр+ид г+арри +и пов+ёл ег+о в кос+ой пере+улок. ага, б+уркнул р+он. москв+а спал+а."
        a.names(raw, accented) { it == "москва" }
        val got = a.entries(Audit.Kind.NAMES).map { it.word to it.variant }
        // «Хагрид» в начале предложения не считается, второе вхождение — считается; «Пойдём» после тире — начало
        // предложения; «Косой» — да (проверять всё равно надо), «Ага» — начало, «Рон» — одна гласная, «Москва» — знает словарь
        assertEquals(listOf("хагрид" to "хагр+ид", "гарри" to "г+арри", "косой" to "кос+ой"), got)
        a.names("Снова Хагрид.", "сн+ова хагр+ид.") { false }
        assertEquals(2, a.entries(Audit.Kind.NAMES).first { it.word == "хагрид" }.count)
    }

    @Test fun snippetIsShortAndAroundTheWord() {
        val long = "Раз два три четыре пять шесть семь восемь девять десять одиннадцать Хагрид двенадцать тринадцать четырнадцать пятнадцать шестнадцать семнадцать"
        assertEquals("десять одиннадцать Хагрид двенадцать тринадцать четырнадцать", Audit.snippet("хагрид", long))
        assertEquals("Хагрид кивнул.", Audit.snippet("хагрид", "Хагрид\tкивнул."))   // короткая целиком, табы в пробелы
    }

    @Test fun persistsAndCaps() {
        val a = Audit(tmp.root)
        a.add(Audit.Kind.NAMES, "творог", "тв+орог", "ел творог\tс молоком")
        a.add(Audit.Kind.NAMES, "творог", "твор+ог", "снова")
        a.flush()
        val b = Audit(tmp.root)
        val e = b.entries(Audit.Kind.NAMES).single()
        assertEquals("тв+орог", e.variant); assertEquals(2, e.count); assertEquals("ел творог с молоком", e.context)
        for (i in 0 until Audit.MAX + 5) b.add(Audit.Kind.NAMES, "слово$i", "сл+ово$i", "")
        assertEquals(Audit.MAX, b.entries(Audit.Kind.NAMES).size)
        assertNull(b.entries(Audit.Kind.NAMES).firstOrNull { it.word == "творог" }) // самое старое вытеснено
        b.remove(Audit.Kind.NAMES, "слово${Audit.MAX + 4}")
        assertEquals(Audit.MAX - 1, Audit(tmp.root).entries(Audit.Kind.NAMES).size)
    }

    /** Та же книга еще раз: имена посчитаны в ней целиком, а не встретились еще столько же. */
    @Test fun wholeBookAgainKeepsCount() {
        val a = Audit(tmp.root); fun count() = a.entries(Audit.Kind.NAMES).single().count
        repeat(2) { a.add(Audit.Kind.NAMES, "хагрид", "хагр+ид", "", 40, whole = true) }
        assertEquals(40, count())
        a.add(Audit.Kind.NAMES, "хагрид", "хагр+ид", ""); assertEquals(41, count())
        a.add(Audit.Kind.NAMES, "хагрид", "хагр+ид", "", 90, whole = true); assertEquals(90, count())
    }

    @Test fun hiddenWordsStayHiddenAndSurviveCap() {
        val a = Audit(tmp.root)
        a.add(Audit.Kind.NAMES, "хагрид", "хагр+ид", "")
        a.hide(Audit.Kind.NAMES, "хагрид", true)
        a.add(Audit.Kind.NAMES, "хагрид", "х+агрид", "снова") // при чтении не всплывает
        assertTrue(a.entries(Audit.Kind.NAMES).isEmpty())
        for (i in 0 until Audit.MAX + 5) a.add(Audit.Kind.NAMES, "слово$i", "сл+ово$i", "")
        a.flush()
        val b = Audit(tmp.root)
        assertEquals(Audit.MAX, b.entries(Audit.Kind.NAMES).size)
        assertEquals(listOf("хагрид"), b.entries(Audit.Kind.NAMES, hidden = true).map { it.word }) // старое, но скрытое — не вытеснено
        b.hide(Audit.Kind.NAMES, "хагрид", false)
        assertEquals(2, b.entries(Audit.Kind.NAMES).first { it.word == "хагрид" }.count)
        b.clear(Audit.Kind.NAMES, hidden = true)
        assertEquals(Audit.MAX + 1, Audit(tmp.root).entries(Audit.Kind.NAMES).size)
    }

    /** "Отменить" возвращает только свою запись: пойманное за эти секунды остается. */
    @Test fun restoreKeepsWhatCameAfter() {
        val a = Audit(tmp.root); fun words() = Audit(tmp.root).entries(Audit.Kind.NAMES).map { it.word to it.count }
        repeat(3) { a.add(Audit.Kind.NAMES, "творог", "тв+орог", "") }
        val e = a.remove(Audit.Kind.NAMES, "творог")!!; assertNull(a.remove(Audit.Kind.NAMES, "творог"))
        a.add(Audit.Kind.NAMES, "хагрид", "хагр+ид", ""); a.restore(Audit.Kind.NAMES, e)
        assertEquals(setOf("хагрид" to 1, "творог" to 3), words().toSet())
        a.remove(Audit.Kind.NAMES, "творог"); a.add(Audit.Kind.NAMES, "творог", "твор+ог", ""); a.restore(Audit.Kind.NAMES, e)
        assertEquals("попалось снова - свежая запись", 1, words().first { it.first == "творог" }.second)
    }

    @Test fun textAndLoadRoundTrip() {
        val a = Audit(tmp.root)
        a.add(Audit.Kind.NAMES, "творог", "тв+орог", "ел творог"); a.hide(Audit.Kind.NAMES, "творог", true)
        val text = a.text(Audit.Kind.NAMES)
        assertEquals("творог\tтв+орог\t1\tел творог\th\n", text)
        val b = Audit(tmp.root); b.clear(Audit.Kind.NAMES, hidden = true)
        b.load(Audit.Kind.NAMES, text)
        assertEquals(listOf("творог"), b.entries(Audit.Kind.NAMES, hidden = true).map { it.word })
    }
}
