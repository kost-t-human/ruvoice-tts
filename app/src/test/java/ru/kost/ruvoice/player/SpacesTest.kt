package ru.kost.ruvoice.player

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.kost.ruvoice.book.BookParser
import ru.kost.ruvoice.book.Spaces
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.text.Rules

class SpacesTest {
    /** Пробел перед знаком - опечатка книги; у французов и немцев он на месте, смайлики и ".NET" тоже. Длина прежняя. */
    @Test fun looseSpacesHidden() {
        fun t(s: String): String { assertEquals(s.length, Spaces.hide(s).length); return Spaces.drop(s) }
        assertEquals("Вошел Корсаков. Сел.", t("Вошел Корсаков . Сел."))
        assertEquals("Собака, а потом кот (рыжий)!", t("Собака , а потом кот ( рыжий ) !"))
        assertEquals("«Круто ты», - сказал он: да", t("« Круто ты » , - сказал он : да"))
        for (same in listOf("", " ", "Привет :) и пока", "Он знает .NET и С", "Он ушел . . . и все", "Он ушел ... и все", "Quoi ? Oui !", "das »Wort« und »klug« da", "на ,5 больше", "слово «да» «нет»")) assertEquals(same, t(same))
    }

    @Test fun noteVoice() {
        val doc = BookParser.parse("""<FictionBook xmlns:l="x"><body><section><p>Слово<a l:href="#n1" type="note">[1]</a>.</p></section></body>
            <body name="notes"><section id="n1"><p>Это « он » .</p></section></body></FictionBook>""".toByteArray(), "a.fb2")
        fun t(tidy: Boolean) = TtsTexts.build(doc.chapters[0].paras[0], 0, doc, true, emptyList(), "Н.", "К.", "", tidy = tidy).text
        assertEquals("Слово Н. Это « он » . К..", t(false)); assertEquals("Слово Н. Это «он». К..", t(true))
    }

    /** Голос без лишних пробелов: предложения целы, а места по-прежнему в тексте книги. */
    @Test fun voiceKeepsPlaces() {
        val s = "Жили в 10 в . до н . э . люди . Потом ушли ."
        val doc = BookParser.parse("<FictionBook><body><section><p>$s</p></section></body></FictionBook>".toByteArray(), "a.fb2")
        val p = doc.chapters[0].paras[0]; assertEquals(s, p.text)
        fun build(tidy: Boolean) = TtsTexts.build(p, 0, doc, true, emptyList(), "", "", "", tidy = tidy)
        assertEquals(s, build(false).text)
        val t = build(true); assertEquals("Жили в 10 в. до н. э. люди. Потом ушли.", t.text)
        assertEquals(s.indexOf("Потом"), t.toSource(t.text.indexOf("Потом"))); assertEquals(s.length, t.toSource(t.text.length))
        assertEquals(listOf(0, s.indexOf("Потом")), Sentences.starts(s, Rules(), Layers.RU, tidy = true).toList())
    }
}
