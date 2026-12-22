package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Номера в именах тестов - грабли из docs/research/formats.md, раздел 4.1. */
class BookCharsetTest {
    private val page = "Глава первая\n\nВечером Ёжик вышел на крыльцо - ветер стих, над рекой стоял туман. \"Пора\", - сказал он себе и зашагал к лесу.\n" +
        "Дорога шла мимо старой мельницы, где давно никто не жил, и объезжала широкий луг.\n"
    private val rich = page + "«Кто там?» — спросила сова… — Это я, №5.\n"
    private val jvm = mapOf("windows-1251" to "windows-1251", "KOI8-U" to "KOI8-U", "IBM866" to "IBM866", "x-mac-cyrillic" to "x-MacCyrillic", "ISO-8859-5" to "ISO-8859-5")

    private fun text(b: ByteArray, declared: String? = null) = BookCharset.decode(b, declared).text

    @Test fun tablesMatchJvm() {
        val bytes = ByteArray(256) { it.toByte() }
        for ((ours, theirs) in jvm + ("windows-1252" to "windows-1252")) {
            val a = BookCharset.decode(bytes, forced = ours).text; val b = String(bytes, charset(theirs))
            // свои отличия: ў в koi8 из KOI8-RU, Ґ и € в новой маковской таблице
            // управляющие знаки выброшены, поэтому сравниваем с пробела
            assertEquals(224, a.takeLast(224).length); for (i in 32..255) if (a[a.length - 256 + i] !in "ўЎґҐ€" && b[i] != '\uFFFD') assertEquals("$ours ${i.toString(16)}", b[i], a[a.length - 256 + i])
        }
    }

    @Test fun g1_onePageInFiveEncodings() {
        for ((ours, theirs) in jvm) {
            val d = BookCharset.decode(page.toByteArray(charset(theirs)))
            assertEquals(ours, d.charset); assertEquals(page, d.text); assertEquals(0, d.bad)
        }
        for (e in listOf("windows-1251", "x-MacCyrillic")) assertEquals(rich, text(rich.toByteArray(charset(e))))
        val u = BookCharset.decode(rich.toByteArray()); assertEquals("UTF-8", u.charset); assertEquals(rich, u.text)
    }

    @Test fun g2_utf16() {
        val fb = "<?xml version=\"1.0\" encoding=\"utf-16\"?>\n<FictionBook><body><section><p>$rich</p></section></body></FictionBook>"
        for (s in listOf(rich, fb, "— Да!\n— Нет…\n— Ну и ну.\n")) for ((n, c) in listOf("UTF-16LE" to Charsets.UTF_16LE, "UTF-16BE" to Charsets.UTF_16BE)) {
            for (bom in listOf("", "\uFEFF")) { val d = BookCharset.decode((bom + s).toByteArray(c)); assertEquals(n, d.charset); assertEquals(s, d.text) }
        }
    }

    @Test fun g3_lyingHeader() {
        for (real in listOf("UTF-8", "windows-1251", "KOI8-U", "IBM866")) for (said in listOf("windows-1251", "utf-8", "utf-16", "koi8-r", "iso-8859-1", "x-user-defined", "чушь"))
            assertEquals("$said, на деле $real", page, text(page.toByteArray(charset(real)), said))
    }

    @Test fun g4_bomFirst() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        assertEquals(rich, text(bom + rich.toByteArray(), "windows-1251"))
        assertEquals("BOM дописан к cp1251", page, text(bom + page.toByteArray(charset("windows-1251"))))
        assertEquals("", text(bom))
    }

    @Test fun g5_mixedLines() {
        for (e in listOf("windows-1251", "KOI8-U", "IBM866")) {
            val b = page.repeat(3).lines().mapIndexed { i, l -> "$l\n".toByteArray(charset(if (i % 2 == 0) "UTF-8" else e)) }.reduce { a, c -> a + c }
            val d = BookCharset.decode(b)
            assertEquals(page.repeat(3) + "\n", d.text); assertEquals("UTF-8+" + if (e == "windows-1251") e else e, d.charset)
        }
    }

    @Test fun almostUtf8() {
        val b = page.repeat(20).toByteArray(); b[b.size / 2] = 0xFF.toByte()
        val d = BookCharset.decode(b)
        assertEquals("UTF-8", d.charset); assertTrue(d.bad in 1..2); assertTrue(d.text.startsWith(page) && d.text.endsWith(page))
        // обрезанный файл: последняя буква без второго байта
        val cut = page.toByteArray().let { it.copyOf(it.size - 3) }
        assertTrue(text(cut).startsWith(page.dropLast(4)))
    }

    @Test fun g6_latinIsNotCyrillic() {
        val fr = "Il était une fois, à l'école, un garçon très âgé déjà ; où allait-il ? Noël passé, il rêvait d'être loin."
        val de = "Der König schläft über dem Fluß, die Mädchen hören zu, und müde Bären gehen nach Süden."
        for (s in listOf(fr, de)) { val d = BookCharset.decode(s.toByteArray(charset("windows-1252"))); assertEquals("windows-1252", d.charset); assertEquals(s, d.text) }
    }

    @Test fun g7_latinStart() {
        val en = "This eBook is for the use of anyone anywhere at no cost and with almost no restrictions whatsoever.\n".repeat(900)
        for ((ours, theirs) in jvm) { val d = BookCharset.decode((en + page).toByteArray(charset(theirs))); assertEquals(ours, d.charset); assertTrue(d.text.endsWith(page)) }
    }

    @Test fun ukrainianAndBelarusian() {
        val uk = "Їхній сусід щойно повернувся з лісу й приніс гриби. Він довго стояв біля хати, дивився на місяць і нічого не говорив. Є ще час."
        val be = "Сёння ў лесе было ціха. Стары ляснік пайшоў да ракі, паглядзеў на ваду і доўга слухаў, як шумяць хвоі."
        for (e in listOf("windows-1251", "KOI8-U", "x-MacCyrillic", "UTF-8")) assertEquals(uk, text(uk.toByteArray(charset(e))))
        for (e in listOf("windows-1251", "IBM866", "x-MacCyrillic", "UTF-8")) assertEquals(be.replace('і', if (e == "IBM866") 'i' else 'і'),
            text(be.replace('і', if (e == "IBM866") 'i' else 'і').toByteArray(charset(e))))
    }

    @Test fun forcedWins() {
        val b = page.toByteArray(charset("KOI8-U"))
        assertEquals(String(b, charset("windows-1251")), BookCharset.decode(b, "koi8-r", "cp1251").text)
        assertEquals("windows-1251", BookCharset.decode(b, "koi8-r", "cp1251").charset)
        for (n in BookCharset.NAMES) assertEquals(n, BookCharset.decode(b, forced = n).charset)
    }

    @Test fun hintDecidesWhenBytesDoNot() {
        // одна буква: байты ничего не говорят
        val b = byteArrayOf(0xC1.toByte())
        assertEquals("а", text(b, "koi8-r")); assertEquals("Б", text(b, "windows-1251"))
        // кодировка не из наших: берем объявленную, если русского в байтах нет
        val pl = "Był sobie król, miał żonę i córkę; żyli długo i szczęśliwie."
        assertEquals(pl, text(pl.toByteArray(charset("windows-1250")), "windows-1250"))
        assertEquals(page, text(page.toByteArray(charset("windows-1251")), "windows-1250"))
        val zh = "从前有座山，山里有座庙，庙里有个老和尚。"
        assertEquals(zh, text(zh.toByteArray(charset("GBK")), "gb2312".let { "GBK" }))
    }

    @Test fun declaredInHead() {
        fun d(s: String) = BookCharset.declared(s.toByteArray(charset("windows-1251")))
        assertEquals("windows-1251", d("<?xml version='1.0' encoding='windows-1251'?><FictionBook>"))
        assertEquals("KOI8-R", d("<html><head><title>Я</title><meta charset=KOI8-R></head>"))
        assertEquals("cp866", d("<HTML><HEAD>" + "<!-- x -->".repeat(500) + "<META HTTP-EQUIV=\"Content-Type\" CONTENT=\"text/html; charset=cp866\">"))
        assertNull(d("Просто текст, где charset=utf-8 упомянут, а encoding=\"x\" тоже."))
        assertNull(BookCharset.declared(ByteArray(0)))
    }

    /** Управляющие знаки чистятся здесь, один раз для всех форматов: NUL и VT - перевод строки, FF остается (граница страницы). */
    @Test fun controlCharsAreGone() {
        val s = "а\u0000б\u000Bв\u0001г\u001Bд\u000Cе\tж\r\nз"; val want = "а\nб\nвгд\u000Cе\tж\r\nз"
        for (c in listOf("UTF-8", "windows-1251", "UTF-16LE")) assertEquals(c, want + page, text((s + page).toByteArray(charset(c))))
        assertEquals("$page\n", text("$page\uFFFE\uFFFF\n".toByteArray()))
    }

    /** Поток отдает то же, что [BookCharset.decode], кусками любого размера. */
    @Test fun sourceReadsTheSame() {
        val mixed = page.toByteArray() + "\n".toByteArray() + page.toByteArray(charset("windows-1251")) + "\nеще\u0000строка".toByteArray()
        for (b in listOf(ByteArray(0), page.repeat(200).toByteArray(), page.repeat(200).toByteArray(charset("KOI8-R")), page.toByteArray(Charsets.UTF_16BE), mixed)) {
            val d = BookCharset.decode(b); val src = BookCharset.open(b); assertEquals(d.charset, src.charset); assertEquals(d.text, src.reader().readText())
            val r = src.reader(); val sb = StringBuilder(); val c = CharArray(7); while (true) { val n = r.read(c, 0, 7); if (n < 0) break; assertTrue(n > 0); sb.append(c, 0, n) }; assertEquals(d.text, sb.toString())
        }
    }

    @Test fun unknownForcedIsIgnored() = assertEquals(page, BookCharset.decode(page.toByteArray(), forced = "нет такой").text)

    @Test fun smallAndBroken() {
        assertEquals("", text(ByteArray(0)))
        assertEquals("Hello", text("Hello".toByteArray()))
        val r = java.util.Random(5)
        repeat(300) { i -> val b = ByteArray(i * 7).also(r::nextBytes); for (dcl in listOf(null, "utf-8", "utf-16", "koi8-r")) BookCharset.decode(b, dcl) }
    }
}
