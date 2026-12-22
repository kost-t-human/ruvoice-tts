package ru.kost.ruvoice.player

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.kost.ruvoice.book.*

class TtsTextTest {
    private fun para(text: String, notes: List<NoteRef> = emptyList(), kind: ParaKind = ParaKind.TEXT, start: Int = 100) =
        Para(kind, text, emptyList(), notes, start)

    private fun doc(notes: Map<String, List<Para>> = emptyMap()) = BookDoc("t", "a", "ru", emptyList(), notes, null)

    private fun build(p: Para, from: Int = 0, d: BookDoc = doc(), footnotes: Boolean = true, edits: List<ParaEdit> = emptyList()) =
        TtsTexts.build(p, from, d, footnotes, edits, "Сноска.", "Конец сноски.", "Иллюстрация.")

    @Test fun tailFromOffset() {
        val t = build(para("Раз. Два."), 5)
        assertEquals("Два.", t.text)
        assertEquals(5, t.toSource(0))
        assertEquals(9, t.toSource(4))
    }

    @Test fun footnoteInserted() {
        val d = doc(mapOf("n1" to listOf(para("Текст сноски."))))
        val t = build(para("Слово[1] дальше.", listOf(NoteRef(8, "n1", "[1]"))), d = d)
        assertEquals("Слово[1] Сноска. Текст сноски. Конец сноски. дальше.", t.text)
        assertEquals(8, t.toSource(10))
        assertEquals(8, t.toSource(t.text.indexOf("Конец")))
        assertEquals(9, t.toSource(t.text.indexOf("дальше") ))
        assertEquals(16, t.toSource(t.text.length))
    }

    @Test fun footnotesOff() {
        val d = doc(mapOf("n1" to listOf(para("Текст сноски."))))
        val t = build(para("Слово[1] дальше.", listOf(NoteRef(8, "n1", "[1]"))), d = d, footnotes = false)
        assertEquals("Слово[1] дальше.", t.text)
        assertEquals(9, t.toSource(9))
    }

    @Test fun image() {
        val t = build(para("", kind = ParaKind.IMAGE))
        assertEquals("Иллюстрация.", t.text)
        assertEquals(0, t.toSource(5))
    }

    @Test fun imageAlt() {
        fun of(alt: String): TtsText {
            val p = para("", kind = ParaKind.IMAGE)
            return build(p, d = doc().copy(images = mapOf(p.start to ImageRef("#i", alt))))
        }
        val t = of("Карта острова")
        assertEquals("Иллюстрация: Карта острова.", t.text)
        for (i in 0..t.text.length) assertEquals(0, t.toSource(i))
        assertEquals("Иллюстрация: Кто там?", of("Кто там?").text)
        assertEquals("Иллюстрация: Карта.", of("Карта. ").text)
        assertEquals("имя файла не читается", "Иллюстрация.", of("image4.jpg").text)
    }

    @Test fun editApplied() {
        val t = build(para("слово дальше", listOf(), start = 100), edits = listOf(ParaEdit(100, 0, 5, "сл+ово")))
        assertEquals("сл+ово дальше", t.text)
        for (i in 0..5) assertEquals(0, t.toSource(i))
        assertEquals(5, t.toSource(6))
        assertEquals(6, t.toSource(7))
        assertEquals(12, t.toSource(t.text.length))
    }

    @Test fun editOfOtherParaIgnored() {
        val t = build(para("слово"), edits = listOf(ParaEdit(7, 0, 5, "х")))
        assertEquals("слово", t.text)
    }

    @Test fun fromInsideEdit() {
        val t = build(para("слово дальше"), from = 2, edits = listOf(ParaEdit(100, 0, 5, "сл+ово")))
        assertEquals("сл+ово дальше", t.text)
        assertEquals(2, t.toSource(3))
        assertEquals(6, t.toSource(7))
    }

    @Test fun fromInsideNoteLabel() {
        val d = doc(mapOf("n1" to listOf(para("Т."))))
        val t = build(para("Слово[1] дальше.", listOf(NoteRef(8, "n1", "[1]"))), from = 6, d = d)
        assertEquals("1] Сноска. Т. Конец сноски. дальше.", t.text)
        assertEquals(6, t.toSource(0))
        assertEquals(8, t.toSource(5))
    }

    @Test fun fromAfterNote() {
        val d = doc(mapOf("n1" to listOf(para("Т."))))
        val t = build(para("Слово[1] дальше.", listOf(NoteRef(8, "n1", "[1]"))), from = 9, d = d)
        assertEquals("дальше.", t.text)
    }

    /** Сноску пропустили: читать с места метки, но без нее; следующая сноска на месте. */
    @Test fun restAfterSkippedNote() {
        val d = doc(mapOf("a" to listOf(para("А.")), "b" to listOf(para("Б."))))
        val p = para("Раз[1] два[2]", listOf(NoteRef(6, "a", "[1]"), NoteRef(13, "b", "[2]")))
        val t = TtsTexts.build(p, 6, d, true, emptyList(), "Сноска.", "Конец сноски.", "Иллюстрация.", afterNote = true)
        assertEquals(" два[2] Сноска. Б. Конец сноски.", t.text)
        assertEquals(7, t.toSource(1))
    }

    @Test fun missingNote() {
        val t = build(para("Слово[1] дальше.", listOf(NoteRef(8, "zz", "[1]"))))
        assertEquals("Слово[1] дальше.", t.text)
    }

    @Test fun twoNotes() {
        val d = doc(mapOf("a" to listOf(para("А.")), "b" to listOf(para("Б."))))
        val p = para("Раз[1] два[2]", listOf(NoteRef(6, "a", "[1]"), NoteRef(13, "b", "[2]")))
        val t = build(p, d = d)
        assertEquals("Раз[1] Сноска. А. Конец сноски. два[2] Сноска. Б. Конец сноски.", t.text)
        assertEquals(6, t.toSource(8))
        assertEquals(13, t.toSource(t.text.length - 3))
        assertEquals(13, t.toSource(t.text.length))
    }

    @Test fun editAndNoteInOnePara() {
        val d = doc(mapOf("a" to listOf(para("А."))))
        val p = para("слово[1] дальше", listOf(NoteRef(8, "a", "[1]")))
        val t = build(p, d = d, edits = listOf(ParaEdit(100, 0, 5, "сл+ово")))
        assertEquals("сл+ово[1] Сноска. А. Конец сноски. дальше", t.text)
        assertEquals(8, t.toSource(t.text.indexOf("Сноска")))
        assertEquals(9, t.toSource(t.text.indexOf("дальше") ))
    }

    @Test fun noteInsideEditRange() {
        val d = doc(mapOf("a" to listOf(para("А."))))
        val p = para("слово дальше", listOf(NoteRef(3, "a", "[1]")))
        val t = build(p, d = d, edits = listOf(ParaEdit(100, 0, 5, "сл+ово")))
        assertEquals("сл+ово Сноска. А. Конец сноски. дальше", t.text)
    }

    @Test fun multiParaNote() {
        val d = doc(mapOf("a" to listOf(para("Раз."), para("Два."))))
        val t = build(para("Х[1]", listOf(NoteRef(4, "a", "[1]"))), d = d)
        assertEquals("Х[1] Сноска. Раз. Два. Конец сноски.", t.text)
    }

    @Test fun noteParaWithStylesIsPlain() {
        val n = Para(ParaKind.TEXT, "Курсив.", listOf(StyleSpan(0, 7, Style.ITALIC)), emptyList(), 0)
        val t = build(para("Х[1]", listOf(NoteRef(4, "a", "[1]"))), d = doc(mapOf("a" to listOf(n))))
        assertEquals("Х[1] Сноска. Курсив. Конец сноски.", t.text)
    }

    @Test fun toSourceClamps() {
        val t = build(para("Раз"))
        assertEquals(0, t.toSource(-3))
        assertEquals(3, t.toSource(99))
    }

    /** Мягкий перенос до правил не доходит, а место в книге считается с ним. */
    @Test fun softHyphenDropped() {
        val t = build(para("за\u00ADмок стоит", emptyList()))
        assertEquals("замок стоит", t.text)
        assertEquals(3, t.toSource(2)); assertEquals(7, t.toSource(6))
    }
}
