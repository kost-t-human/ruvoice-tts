package ru.kost.ruvoice.player

import org.junit.Assert.*
import org.junit.Test

class OwnTextTest {
    private val url = "https://news.example/a?b=1#:~:text=%D0%A2"

    @Test fun plainTextStays() {
        assertEquals("Первая строка.\nВторая.", OwnText.prepare("  \n Первая строка.\nВторая. \n"))
        val long = "Слово за слово. ".repeat(12_500).trim()   // 200 000 знаков
        assertEquals(long, OwnText.prepare(long))
        assertEquals("Привет 👋🏽", OwnText.prepare("Привет 👋🏽"))
        assertEquals("👍", OwnText.prepare("👍"))
    }

    @Test fun linkAloneIsNotText() {
        for (s in listOf(url, " $url\n", "\"$url\"", "WWW.site.ru", "$url\n$url", "***\n$url", "\"...\"\n$url")) assertNull(s, OwnText.prepare(s))
    }

    @Test fun trailingLinkIsCutWithBrowserQuotes() {
        assertEquals("Текст статьи.", OwnText.prepare("Текст статьи.\n$url"))
        assertEquals("Текст статьи.", OwnText.prepare("\"Текст статьи.\"\n $url"))
        assertEquals("Он сказал \"да\" и ушел", OwnText.prepare("\"Он сказал \"да\" и ушел\"\n$url"))
        assertEquals("Текст", OwnText.prepare("“Текст”\r\n\r\n$url"))
    }

    @Test fun ownQuotesAndLinksInsideStay() {
        assertEquals("\"Да\" и \"нет\"", OwnText.prepare("\"Да\" и \"нет\"\n$url"))
        assertEquals("«Да» и «нет»", OwnText.prepare("«Да» и «нет»\n$url"))
        assertEquals("\"Цитата\"", OwnText.prepare("\"Цитата\""))
        assertEquals("Смотри $url", OwnText.prepare("Смотри $url"))
        assertEquals("Раз\n$url\nдва", OwnText.prepare("Раз\n$url\nдва"))
    }

    @Test fun nothingToRead() { for (s in listOf("", " \n\t\u00A0", "\u200B\uFEFF", "***", "...")) assertEquals("", OwnText.prepare(s)) }

    /** Название в список книг уходит наше, даже если текст похож на html или fb2 со своим названием. */
    @Test fun docKeepsGivenTitleAndTags() {
        val d = OwnText.doc("<html><head><title>Тайна</title></head><body><p>Раз</p><p>Два</p></body></html>".toByteArray(), "Текст от 12/22, 2:05 PM")
        assertEquals("Текст от 12/22, 2:05 PM", d.title)
        assertTrue("<title>Тайна</title>" in d.chapters[0].paras[0].text)
        assertEquals("Привет", OwnText.doc("Привет".toByteArray(), "").chapters[0].paras[0].text)
    }

    @Test fun knowsItsFiles() {
        val name = OwnText.name("a".repeat(40))
        assertTrue(OwnText.mine("file:///data/user/0/ru.kost.ruvoice/files/books/$name"))
        assertFalse(OwnText.mine("file:///data/user/0/ru.kost.ruvoice/files/books/${"a".repeat(40)}.txt"))
        assertFalse(OwnText.mine("content://x/books/$name"))
    }
}
