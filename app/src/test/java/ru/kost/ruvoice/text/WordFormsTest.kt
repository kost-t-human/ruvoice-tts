package ru.kost.ruvoice.text

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import ru.kost.ruvoice.TestData
import java.io.File
import java.util.TreeMap

class WordFormsTest {
    /** "р+она", под вопросом - "р+она?". */
    private fun of(said: String, vararg book: String) = WordForms.of(said.replace("+", ""), said) { it in book }.map { it.said + if (it.sure) "" else "?" }
    private fun inBook(said: String, vararg book: String) = WordForms.of(said.replace("+", ""), said) { it in book }.filter { it.word in book }.map { it.said + if (it.sure) "" else "?" }

    @Test fun stemStressStays() {
        assertEquals(listOf("р+она", "р+ону", "р+оном", "р+оне"), of("р+он"))
        assertEquals("чужих слов с тем же началом нет", listOf("р+она", "р+ону"), inBook("р+он", "рона", "рону", "ронять", "роняет", "роняй"))
        assertEquals("по косвенной форме", listOf("р+он", "р+ону"), inBook("р+она", "рон", "рону"))
        assertEquals(listOf("дюп+она", "дюп+оном"), inBook("дюп+он", "дюпона", "дюпоном"))
        assertEquals(listOf("игорьк+а?"), inBook("игор+ёк", "игорька"))
        assertEquals(listOf("п+ашкой", "п+ашек"), inBook("п+ашка", "пашкой", "пашек"))
        assertTrue(of("в+яземский").containsAll(listOf("в+яземского", "в+яземским", "в+яземская", "в+яземскую")))
        assertTrue(of("хрущ+ёв").containsAll(listOf("хрущ+ёва", "хрущ+ёвым", "хрущ+ёвой", "хрущ+ёвых")))
        assertEquals(listOf("гр+иши", "гр+ише", "гр+ишу", "гр+ишей"), of("гр+иша"))
        assertEquals(listOf("мар+ии", "мар+ию", "мар+ией"), of("мар+ия"))
    }
    @Test fun endingStressMovesUnderQuestion() {
        assertEquals(listOf("дюпуаз+ы?", "дюпуаз+ой?"), inBook("дюпуаз+а", "дюпуазы", "дюпуазой"))
        assertEquals("и ё", listOf("иль+и?", "иль+ёй?", "иль+ёй?"), inBook("иль+я", "ильи", "ильей", "ильёй"))
        assertEquals("чье ударение, не видно", listOf("бород+ина?"), inBook("бород+ин", "бородина"))
        assertEquals(listOf("ильич+а?", "ильич+ом?"), inBook("иль+ич", "ильича", "ильичом"))
        assertTrue("Толст+ой - Толст+ого", of("толст+ой", "толстого").containsAll(listOf("толст+ого", "толст+ому", "толст+ым")))
        assertEquals("несколько Иванов или фамилия", listOf("ив+анов?"), inBook("ив+ан", "иванов"))
        assertEquals("Иванов - не Иваны", listOf("иван+ова"), inBook("иван+ов", "иванова", "ивана"))
    }
    @Test fun unclearIsNotGuessed() {
        for (w in listOf("г+арри", "дюм+а", "от+елло", "г+оголь", "кун+ец", "л+ев", "жан-ж+ак", "дюпр+е")) assertEquals(w, emptyList<String>(), of(w))
        assertEquals(emptyList<WordForms.Form>(), WordForms.of("рон", "рон") { true })
        assertEquals("не те буквы", emptyList<WordForms.Form>(), WordForms.of("рон", "р+он+а") { true })
        assertEquals(emptyList<WordForms.Form>(), WordForms.of("ron", "r+on") { true })
        assertEquals(emptyList<WordForms.Form>(), WordForms.of("рон", "рон+") { true })
    }
    @Test fun replacementDeclinesToo() {
        val known = setOf("речек", "речка")
        fun of(word: String, to: String, vararg book: String) = WordForms.replaced(word, to, { it in book }) { it in known }.filter { it.word in book }.map { "${it.word}=${it.said}" + if (it.sure) "" else "?" }
        assertEquals(listOf("река=речка", "реку=речку", "рекой=речкой", "рек=речек"), of("реки", "речки", "река", "реку", "рекой", "рек"))
        assertEquals(listOf("рона=Ронна", "рону=Ронну"), of("рон", "Ронн", "рона", "рону"))
        assertEquals(listOf("федора=Фёдора"), of("федор", "Фёдор", "федора"))
        assertEquals(listOf("хрущев=Хрущ+ёв", "хрущевым=Хрущ+ёвым"), of("хрущева", "Хрущ+ёва", "хрущев", "хрущевым"))
        assertEquals(listOf("кузьмы=Козьм+ы?"), of("кузьма", "Козьм+а", "кузьмы"))
        assertEquals("окончания разные", emptyList<String>(), of("рон", "Р+онни", "рона") + of("гоша", "Георгий", "гоши") + of("реки", "лошади", "рекой") + of("рон", "Рон Уизли", "рона") + of("рон", "", "рона"))
    }

    // --- проверка на именах с известными ударениями: Викисловарь (tools/wikt_forms.py), AOT (tools/aot_forms.py) и narusco

    private class Tally { var ok = 0; var n = 0; val bad = ArrayList<String>() }
    private val tallies = TreeMap<String, Tally>()
    private fun add(key: String, ok: Boolean, bad: String) { tallies.getOrPut(key) { Tally() }.let { it.n++; if (ok) it.ok++ else it.bad += bad } }
    private fun add(r: WordForms.Row, from: String, gold: Set<String>) {
        val ok = r.form.said in gold; val sure = if (r.form.sure) "отмечен" else "нет"
        for (k in listOf("${r.place} ${r.parse.type} $sure", "$sure ВСЕГО ${r.place}")) add(k, ok, "$from: ${r.form.said}, а не $gold")
    }
    private fun report(name: String) {
        println("== $name"); for ((k, t) in tallies) println("%-28s %6d %5.1f %%  %s".format(k, t.n, 100.0 * t.ok / t.n, t.bad.distinct().take(5).joinToString("; ")))
        val sure = tallies.filterKeys { it.startsWith("отмечен") }.values
        assertTrue("$name: отмеченных верно не меньше 97 %", sure.sumOf { it.ok } >= sure.sumOf { it.n } * 0.97 && sure.sumOf { it.n } > 1000)
        for ((k, t) in tallies) if (k.endsWith(" отмечен") && t.n >= 30) assertTrue("$k ${t.ok} из ${t.n}", t.ok >= t.n * 0.97)
    }
    private fun near(path: String) = File(TestData.root().parentFile, path).also { assumeTrue("нет $it", it.exists()) }

    /** Парадигмы имен: лемма - форма - ударения. */
    private fun paradigms(path: String, takes: (List<String>) -> Boolean): Map<String, Map<String, Set<String>>> {
        val out = HashMap<String, HashMap<String, HashSet<String>>>()
        near(path).forEachLine { l ->
            if ("name" !in l && "patr" !in l) return@forEachLine
            val c = l.split('\t'); if ('-' in c[0]) return@forEachLine
            for (v in c.drop(1)) { val s = v.substringBefore(' '); if (s.count { it == '+' } != 1) continue
                for (a in v.substringAfter(' ').split('|')) { val p = a.split(':'); if (p.size > 2 && takes(p)) out.getOrPut(p[0]) { HashMap() }.getOrPut(c[0]) { HashSet() } += s } }
        }
        return out.filterValues { it.size > 3 }
    }
    private fun check(name: String, all: Map<String, Map<String, Set<String>>>) {
        for ((lemma, forms) in all) for (from in listOf(lemma) + forms.keys.sorted().filterIndexed { i, _ -> i % 4 == 1 }) {   // правят не всегда именительный
            val said = forms[from]?.singleOrNull() ?: continue
            for (r in WordForms.rows(from, said) { it in forms }) forms[r.form.word]?.let { add(r, said, it) }
        }
        report("$name, лемм ${all.size}")
    }
    @Test fun wiktionaryNames() = check("Викисловарь", paradigms("silero-tts-android/app/build/wikt_forms.tsv") { it[1] == "name" && it[2] != "alternative" })
    @Test fun aotNames() = check("AOT", paradigms("silero-tts-android/app/build/aot_forms.tsv") { p -> p[1] == "N" && p[2].split(',').any { it == "name" || it == "surname" || it == "patr" } })

    /** Живой текст: рядом стоят и чужие имена с тем же началом. */
    @Test fun naruscoNames() {
        val v = "аеёиоуыэюя"; val caps = HashMap<String, HashMap<String, Int>>(); val low = HashSet<String>(); val met = HashSet<String>()
        near("narusco/narusco_snippets.txt").forEachLine { l ->
            for (m in Regex("[А-Яа-яЁё][а-яё\u0301]*").findAll(l)) {
                val w = m.value; val bare = w.replace("\u0301", "").lowercase(); if (w[0].isLowerCase()) { low += bare; continue }
                if (w.length < 3 || !met.add(l.substring(maxOf(0, m.range.first - 25), minOf(l.length, m.range.last + 25)))) continue   // одно место есть в нескольких выдачах
                if (l.substring(0, m.range.first).trimEnd().let { it.isEmpty() || it.last() in ".!?:-\"«(…" }) continue
                val at = w.indexOf('\u0301').let { if (it > 0 && it == w.lastIndexOf('\u0301')) it - 1 else if (it < 0) (bare.indexOf('ё').takeIf { it >= 0 } ?: bare.indices.singleOrNull { i -> bare[i] in v } ?: -1) else -1 }
                if (at >= 0 && bare[at] in v) caps.getOrPut(bare) { HashMap() }.merge(bare.replaceRange(at, at, "+"), 1, Int::plus)
            }
        }
        val names = caps.filterKeys { it !in low }
        for ((w, s) in names) { val said = s.maxByOrNull { it.value }!!.key; for (r in WordForms.rows(w, said) { it in names }) names[r.form.word]?.let { add(r, said, it.keys) } }
        report("narusco, имен ${names.size}")
    }
}
