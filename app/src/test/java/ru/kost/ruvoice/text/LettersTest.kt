package ru.kost.ruvoice.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LettersTest {
    @Test fun wrapsOnlyLetterSets() {
        for ((from, to) in listOf(
            "а\\p{L}б" to "а(?-i:\\p{L})б", "\\p{L}+" to "(?-i:\\p{L}+)", "\\p{L}{2,3}?к" to "(?-i:\\p{L}{2,3}?)к",
            "(?<![\\p{L}+-])ул\\.?" to "(?<![(?-i:\\p{L}+-])ул\\.?".replace("[(?-i:", "(?-i:[").replace("-])", "-]))"),
            "[^\\p{L}\\]]*[а-я]+" to "(?-i:[^\\p{L}\\]]*)[а-я]+",
            "[\\p{L}&&[а-я]]+" to "[\\p{L}&&[а-я]]+", "[\\p{L}\\p{Lu}]" to "[\\p{L}\\p{Lu}]", "\\Q\\p{L}\\E\\d" to "\\Q\\p{L}\\E\\d",
            "\\\\p{L" to "\\\\p{L", "[а-я]" to "[а-я]")) assertEquals(to, letters(from))
        // кривой шаблон не вешает разбор, ошибку даст сама сборка
        for (bad in listOf("\\p{L}{", "[\\p{L}", "[\\p{L}\\")) letters(bad)
    }

    @Test fun sameMatches() {
        val text = "Ул. ЛЕНИНА, д.5-к+1 и kВт\u212A ſ Ⅷ-й"
        for (p in listOf("(?<![\\p{L}\\d])ул\\.\\s*(\\p{L}+)", "[\\p{L}+-]+", "([^\\p{L}])д", "\\p{L}{2,}?н", "к[\\p{L}]?"))
            assertEquals(p, kotlin.text.Regex(p, setOf(RegexOption.IGNORE_CASE)).findAll(text).map { it.range to it.value }.toList(),
                Regex(p, RegexOption.IGNORE_CASE).findAll(text).map { it.range to it.value }.toList())
        assertTrue(Rules.isEditField("Текст, окно  Редактирования", Rules.EDIT_FIELD_MARKERS))
        assertTrue(!Rules.isEditField("Текст, окно редактирования", "поле"))
    }
}
