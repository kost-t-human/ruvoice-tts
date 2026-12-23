package ru.kost.ruvoice.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.reader.OtherForm.Doubt.*
import ru.kost.ruvoice.reader.OtherForms.Now

class OtherFormsTest {
    private fun para(t: String) = Para(ParaKind.TEXT, t, emptyList(), emptyList(), 0)
    /** Слово [word] книги [text] станет читаться [say]. [now] - как движок читает слова сейчас, [table] - слова таблицы склонений. */
    private fun find(text: String, word: String, say: String, book: Boolean = true, table: Set<String> = emptySet(), edits: List<ParaEdit> = emptyList(), now: Map<String, Now> = emptyMap()): List<OtherForm> {
        val p = para(text); val at = text.indexOf(word)
        val low = now.mapKeys { it.key.lowercase() }
        return OtherForms.find(Pronounce(p, at until at + word.length), say, book, edits, OtherForms.seen(sequenceOf(p), word.take(2).lowercase())!!, { it in table }, { it.endsWith("ть") }) { l -> l.associateWith { low[it.lowercase()] ?: Now(null) } }!!
    }
    private fun List<OtherForm>.show() = map { "${it.word} ${it.said} ${it.n}" + (it.doubt?.let { d -> " $d" } ?: "") }

    @Test fun nameInBook() {
        val t = "Рон ушел. Увидел Рона. Рону дали, Рону. Не ронять! РОНОМ. Ро\u0301не, Ро\u00ADне."
        assertEquals(listOf("Рону Р+ону 2", "Роне Р+оне 2", "Рона Р+она 1", "Роном Р+оном 1"), find(t, "Рон", "Р+он").show())
        assertEquals("и так верно", listOf("Рону Р+ону 2"), find(t, "Рон", "Р+он", now = listOf("Рона", "Роном", "Роне").associateWith { Now("Р+" + it.drop(1)) }).show())
        assertEquals("для всех книг - и те, каких нет", listOf("Дюпона Дюп+она 1", "Дюпону Дюп+ону 0", "Дюпоном Дюп+оном 0", "Дюпоне Дюп+оне 0"), find("Дюпон и Дюпона.", "Дюпон", "Дюп+он", book = false).show())
        assertEquals("ударение на окончании - под вопросом", listOf("Дюпуазы Дюпуаз+ы 1 STRESS"), find("Дюпуаза у Дюпуазы.", "Дюпуаза", "Дюпуаз+а").show())
        assertEquals("замена", listOf("Рона Ронна 1"), find("Рон и Рона, а он ронял.", "Рон", "Ронн").show())
        assertEquals("не читать", 0, find(t, "Рон", "").size)
    }
    /** "Марка" - и падеж Марка, и почтовая марка: не отмечена, а отмеченная вручную правит только с заглавной. */
    @Test fun otherWordSpelledTheSame() {
        val f = find("Марк видел Марка. Марку тоже. Наклеил марку.", "Марк", "М+арк")
        assertEquals(listOf("Марка М+арка 1", "Марку М+арку 2 OTHER"), f.show())
        assertEquals(Dicts.Kind.STRESS to "марка м+арка", f[0].line()); assertEquals(Dicts.Kind.REPLACE to "\$Марку = М+арку", f[1].line())
        assertEquals("имени в таблице нет, а слово есть", listOf("Рона Р+она 1 OTHER"), find("Рон и Рона.", "Рон", "Р+он", table = setOf("рона")).show())
        assertEquals("читается по-разному", listOf("Рона Р+она 1 OTHER"), find("Рон и Рона.", "Рон", "Р+он", now = mapOf("Рона" to Now("Р+она", homo = true))).show())
        assertEquals("в словаре другое ударение", listOf("Рона Р+она 1 OTHER"), find("Рон и Рона.", "Рон", "Р+он", now = mapOf("Рон" to Now("Р+он"), "Рона" to Now("Рон+а", listed = true))).show())
        assertEquals("ошибка у них общая", listOf("Доналда Д+оналда 1"), find("Доналд и Доналда.", "Доналд", "Д+оналд", now = mapOf("Доналд" to Now("Дон+алд", listed = true), "Доналда" to Now("Дон+алда", listed = true))).show())
    }
    @Test fun commonWords() {
        val table = setOf("творог", "творога", "река", "реки", "реку")
        assertEquals("ударение то же, что было у слова", listOf("творога тв+орога 1"), find("Любит творог, много творога.", "творог", "тв+орог", table = table, now = mapOf("творог" to Now("твор+ог"), "творога" to Now("твор+ога", listed = true))).show())
        assertEquals("подвижное - как в словаре", 0, find("Через реку. Эта река, те реки.", "реки", "р+еки", table = table, now = mapOf("реки" to Now("рек+и"), "река" to Now("рек+а"), "реку" to Now("рек+у"))).size)
        assertEquals("глагол", 0, find("Стал ронять. Роня.", "ронять", "рон+ять").size)
        assertEquals("нового слова в таблице нет", listOf("хоббита х+оббита 1"), find("Это хоббит, вижу хоббита.", "хоббит", "х+оббит").show())
        assertEquals("не бывает - не предлагать", 0, find("Павел.", "Павел", "П+авел", book = false, table = setOf("павел", "павла")).size)
        assertEquals("фраза", 0, find("Старый замок.", "Старый замок", "Ст+арый зам+ок").size)
    }
    @Test fun ownEditsStay() {
        val t = "Рон и Рона."; val e = ParaEdit(ParaEdit.BOOK, 0, 0, "Рон+а", "рона")
        assertEquals(listOf("Рона Р+она 1 OWN"), find(t, "Рон", "Р+он", edits = listOf(e)).show())
        assertEquals("уже так", 0, find(t, "Рон", "Р+он", edits = listOf(e.copy(replacement = "Р+она"))).size)
        assertEquals("из книги - во все книги", "Рона Р+она 1", find(t, "Рон", "Р+он", book = false, edits = listOf(e.copy(replacement = "Р+она"))).show()[0])
        assertEquals(listOf("Рона Р+она 1 OWN"), find(t, "Рон", "Р+он", now = mapOf("Рона" to Now("Рон+а", own = true))).show())
        val f = find(t, "Рон", "Р+он"); val here = ParaEdit(5, 0, 3, "Рон", "Рон")
        assertEquals(listOf(here, ParaEdit(ParaEdit.BOOK, 0, 0, "Р+она", "рона")), OtherForm.save(listOf(e, here), f, Pronounce.Scope.BOOK))
        assertEquals("строку списка правка книги заглушила бы", listOf(here), OtherForm.save(listOf(e, here), f, Pronounce.Scope.ALL))
    }
    @Test fun scanStops() = assertNull(OtherForms.seen(generateSequence { para("Рон") }, "ро") { true })
}
