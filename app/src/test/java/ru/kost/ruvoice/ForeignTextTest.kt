package ru.kost.ruvoice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.kost.ruvoice.text.*
import java.io.File

class ForeignTextTest {
    private val models = object : StressModels {
        override fun accentor(words: List<String>): Pair<Array<FloatArray>, Array<FloatArray>> =
            Pair(Array(words.size) { FloatArray(10).also { it[0] = 1f } }, Array(words.size) { FloatArray(7) })
        override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size)
    }
    companion object {
        private val assets = File(TestData.root(), "app/src/main/assets")
        private val d by lazy { TestData.data() }
        private val dict by lazy { HashMap<String, String>().apply { File(assets, "dicts/stress/Системный.txt").forEachLine { l -> DictLines.parseStress(l)?.let { put(it.first.lowercase(), it.second.lowercase()) } } } }
        private val system by lazy { Replacements.parse(File(assets, "dicts/replace/Системный.txt").readLines()) }
    }
    @Before fun morph() { Normalizer.morph = Morph.open(File(assets, "morph.bin")) }

    private val rules = Rules().with("hard_e", false)
    private fun all(t: String, look: ForeignText.Look = ForeignText.Look(), rules: Rules = this.rules) = Pipeline.plan(t, d, 0, 0, rules = rules).map { s ->
        ForeignText.make(Marks.parse(s.text, 0).text, look) { p ->
            val x = system.apply(p)
            Stress(d, models, dict, rules, yo = null, hardE = null).apply(Layers.RU.prepare(x, d.allowed, rules), x)
        }
    }

    private fun one(t: String, look: ForeignText.Look = ForeignText.Look()) = all(t, look).joinToString(" ")

    /** Обычное написание, регистр и знаки остаются, числа и сокращения словами. Ударения неизвестных слов ставит заглушка - на первую гласную. */
    @Test fun wordsKeepSpelling() {
        assertEquals("– Кт+о-то есть? – спр+осил он, то есть кр+икнул н+а голову в+ыше.", one("— Кто-то есть? — спросил он, т. е. крикнул на голову выше."))
        assertEquals("Он шёл п+о воду, з+а город.", one("Он шёл по воду, за город."))
        assertEquals("В т+ысяча д+евятьсот с+емнадцатом год+у б+ыло пять пр+оцентов.", one("В 1917 году было 5 %."))
        assertEquals("Н+омер пять и п+араграф семь.", one("№ 5 и §7."))
        assertEquals("Сэ шэ а и н+ато.", one("США и НАТО."))
        assertEquals("Пот+ом в+ера.", one("Потомъ вѣра."))
        assertEquals("Ск+ажи-ка, д+ядя…", one("Скажи-ка, дядя..."))
        assertEquals("Всё +это – ложь ск+азал Пётр п+ервый.", one("«Всё это — ложь», — сказал Пётр I."))
    }

    /** Найдено на 15 тысячах абзацев библиотеки (ForeignBooksTest). */
    @Test fun nothingUnreadableLeft() {
        assertEquals("К+орабль Т+онера-дв+а.", one("Корабль Тонера-2."))
        assertEquals("Бр+оненосец Мэн! Пот+ом т+ихо.", one("Броненосец «Мэн»![2] Потом тихо."))
        assertEquals("В шк+оле с+адике, и +или.", one("В школе/садике, и/или."))
        assertEquals("В эсэсэс+эр.", one("В СССР."))
        assertEquals("По п+оводу", one("По по\u00ADводу"))
    }

    /** Слово заглавными движок принимает за сокращение и читает по буквам (жалоба на MyTTS, 28.12.2026). */
    @Test fun capsAsWords() {
        assertEquals("Он вош+ел в дом.", one("ОН ВОШЕЛ В ДОМ.").replace("в+ошел", "вош+ел"))
        assertEquals("Это был он, а не я.", one("Это был ОН, а не я.", ForeignText.Look(ForeignText.Sign.NONE)))
        assertEquals("Мама и я.", one("МАМА И Я.", ForeignText.Look(ForeignText.Sign.NONE)))
        assertEquals(one("Я работал в МВД в XIV веке."), one("Я работал в МВД в XIV веке.").also { assertTrue(it, "М" !in it) })
        assertTrue("ООО - не вздох", "ООО" in one("Договор с ООО подписан.", ForeignText.Look(ForeignText.Sign.NONE)))
        // сокращения читает сам движок: строчными только то, что точно не сокращение, - от трех слов заглавными подряд
        val own = ForeignText.Look(ForeignText.Sign.NONE, abbr = true); val off = rules.with("spell_cyr", false).with("spell_lat", false)
        assertEquals("МВД РФ сообщило.", all("МВД РФ сообщило.", own, off).joinToString(" "))
        assertEquals("ГУ МВД РФ сообщило.", all("ГУ МВД РФ сообщило.", own, off).joinToString(" "))
        assertEquals("Кто это сделал?", all("КТО ЭТО СДЕЛАЛ?", own, off).joinToString(" "))
    }

    @Test fun signs() {
        fun s(sign: ForeignText.Sign, homo: ((String) -> Boolean)? = null) = one("Замо́к закрыт, а я з+амок видел, ёлка.", ForeignText.Look(sign, homo))
        assertEquals("Зам+ок з+акрыт, а я з+амок в+идел, ёлка.", s(ForeignText.Sign.PLUS))
        assertEquals("Замо\u0301к за\u0301крыт, а я за\u0301мок ви\u0301дел, ёлка.", s(ForeignText.Sign.ACUTE))
        assertEquals("Замок закрыт, а я замок видел, ёлка.", s(ForeignText.Sign.NONE))
        assertEquals("Замо'к закрыт, а я за'мок видел, ёлка.", s(ForeignText.Sign("'", true), { it == "замок" }))
    }

    @Test fun latinAsWritten() {
        assertEquals("Он к+упил iPhone п+ятнадцать Pro в д+евятнадцатом в+еке, гл+ава четвёртая.", one("Он купил iPhone 15 Pro в XIX веке, глава IV.", ForeignText.Look(latin = true)))
        assertEquals("Never give up, п+овторял дед, Wi-Fi, сл+абый.", one("«Never give up», повторял дед, Wi-Fi, слабый.", ForeignText.Look(latin = true)))
        assertEquals("Стр+аница – Google – +или MacBook, пять штук.", one("Страница – Google – или MacBook, 5 штук.", ForeignText.Look(latin = true)))
        assertEquals("Mail, д+ядя.", one("Mail, дядя.", ForeignText.Look(latin = true)))
        assertEquals("Сеть пять G, mp три, Windows +одиннадцать, B два B, сто Mb.", one("Сеть 5G, mp3, Windows11, B2B, 100Mb.", ForeignText.Look(latin = true)))
        assertEquals("GPT ч+етыре, F ш+естнадцать.", one("GPT-4, F-16.", ForeignText.Look(latin = true)))
    }

    @Test fun probe() {
        for (t in File(System.getenv("FG_PROBE") ?: return).readLines()) println("FG| $t\n  -> " + all(t).joinToString(" | ") + "\n  ла " + all(t, ForeignText.Look(ForeignText.Sign.ACUTE, latin = true)).joinToString(" | "))
    }
}
