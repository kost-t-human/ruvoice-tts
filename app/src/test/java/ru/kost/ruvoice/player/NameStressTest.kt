package ru.kost.ruvoice.player

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.kost.ruvoice.Audit
import ru.kost.ruvoice.TestData
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.text.Stress
import ru.kost.ruvoice.text.StressModels

class NameStressTest {
    private fun find(vararg t: String) = NameStress.find(t.map { Para(ParaKind.TEXT, it, emptyList(), emptyList(), 0) })

    @Test fun onlyNamesMarkedOneWay() {
        assertEquals(mapOf("дюпуаза" to "дюпуаз+а", "жинто" to "ж+инто"), find("Вошла Дюпуаза\u0301. За ней Жи\u0301нто-младший.", "Дюпуаза молчала."))
        assertEquals("строчными - слово", emptyMap<String, String>(), find("За\u0301мок стоял.", "Этот замок старый."))
        assertEquals("строчными и со знаком", emptyMap<String, String>(), find("За\u0301мок стоял. Это за\u0301мок."))
        assertEquals("знак не сразу", emptyMap<String, String>(), find("Пашка пришел.", "Пашка\u0301! - позвали его."))
        assertEquals("от Витёк", emptyMap<String, String>(), find("Витька\u0301 не было."))
        assertEquals("по-разному", emptyMap<String, String>(), find("Ке\u0301нта и Кента\u0301."))
        assertEquals("два знака, один слог, капс, знак на согласной", emptyMap<String, String>(), find("Ба\u0301лато\u0301н, Жа\u0301к, ДЮПУАЗА\u0301, Дюп\u0301уаза"))
        assertEquals("размечено все", emptyMap<String, String>(), find((0..1100).joinToString(" ") { i -> "Имя" + "$i".map { "бвгджзклмн"[it - '0'] }.joinToString("а") + "о\u0301" }))
    }

    /** Чего не знает никто, звучит как у автора; слово словаря и правка человека остаются. */
    @Test fun underTheDictionary() {
        val d = TestData.data(); val mine = mapOf("жинто" to "жинт+о")
        val names = mapOf("дюпуаза" to "дюпуаз+а", "жинто" to "ж+инто", "его" to "+его").filterKeys { !Audit.known(d, mine)(it) }
        val models = object : StressModels {
            override fun accentor(words: List<String>) = Pair(Array(words.size) { FloatArray(10) }, Array(words.size) { FloatArray(7) })
            override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size)
        }
        assertEquals("жинт+о +и дюпуаз+а", Stress(d, models, NameStress.Under(names, mine)).apply("жинто и дюпуаза"))
        assertEquals(setOf("дюпуаза"), names.keys)
    }
}
