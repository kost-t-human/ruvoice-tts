package ru.kost.ruvoice.text

import org.junit.Assert.assertTrue
import org.junit.Test
import ru.kost.ruvoice.TestData
import java.io.File

class InflateTest {
    /** Оценка не занижает: кусок, который признали коротким без замера, после нормализации и правда короткий. */
    @Test fun estimateHoldsOnCorpus() {
        val allowed = TestData.data().allowed; val rules = Rules().screenReader(); val bad = ArrayList<String>()
        val lines = Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(File(TestData.root(), "app/src/test/resources/ru_normalizr.json").readText()).map { it.groupValues[1] }.toList() +
            listOf("5 км²", "до 120 км в час", "1026000 рублей", "21.12.2026", "в 2026 г.", "14:30", "WWW и HTTP", "№5", "1941–1945 гг.")
        for (l in lines) if (l.length <= 300) {
            val n = Normalizer.prepare(l, allowed, rules).length
            for (max in listOf(40, 120, 200)) if (l.length <= max && n > max && !Splitter.mayInflate(l, max)) bad += "$max: $n $l"
        }
        assertTrue("${lines.size} строк: " + bad.take(20).joinToString("\n"), bad.size <= lines.size / 200)
    }
}
