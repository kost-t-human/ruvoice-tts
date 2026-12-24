package ru.kost.ruvoice

import org.junit.Assume.assumeTrue
import org.junit.Test
import ru.kost.ruvoice.text.*
import java.io.File

/** Абзацы книг через текст для чужого движка: ни одно слово не пропало и не лишнее против того, что прочел бы голос RuVoice, и ничего чужого в тексте
 * не осталось. Книги - в resources/local/foreign_lines.txt (в git их нет), отчет - build/foreign_books.txt. */
class ForeignBooksTest {
    @Test fun nothingLostOrLeft() {
        val f = File(TestData.root(), "app/src/test/resources/local/foreign_lines.txt"); assumeTrue(f.exists())
        val assets = File(TestData.root(), "app/src/main/assets"); val d = TestData.data(); Normalizer.morph = Morph.open(File(assets, "morph.bin"))
        val dict = HashMap<String, String>().apply { File(assets, "dicts/stress/Системный.txt").forEachLine { l -> DictLines.parseStress(l)?.let { put(it.first.lowercase(), it.second.lowercase()) } } }
        val system = Replacements.parse(File(assets, "dicts/replace/Системный.txt").readLines())
        val models = object : StressModels {
            override fun accentor(words: List<String>) = Pair(Array(words.size) { FloatArray(10).also { it[0] = 1f } }, Array(words.size) { FloatArray(7) })
            override fun homo(ids: List<LongArray>, starts: LongArray, ends: LongArray) = FloatArray(ids.size)
        }
        val rules = Rules().with("hard_e", false); val stress = Stress(d, models, dict, rules, yo = null, hardE = null)
        fun words(t: String) = t.replace("+", "").split(Regex("\\s+")).map { Marks.key(it).replace('ё', 'е') }.filter { it.isNotEmpty() }
        val kinds = java.util.TreeMap<String, ArrayList<String>>(); var n = 0; var chars = 0L; var ns = 0L
        // весь набор - FOREIGN_ALL=1, две с половиной минуты
        f.readLines().let { if (System.getenv("FOREIGN_ALL") == null) it.take(3000) else it }.forEach { line ->
            for (s in Pipeline.plan(line, d, 0, 0, rules = rules)) {
                var said = ""; val t0 = System.nanoTime()
                val src = Marks.parse(s.text, 0).text
                val out = ForeignText.make(src, ForeignText.Look()) { p -> val x = system.apply(p); stress.apply(Layers.RU.prepare(x, d.allowed, rules), x).also { said = it } }
                ns += System.nanoTime() - t0; n++; chars += src.length
                fun bad(kind: String) { kinds.getOrPut(kind) { ArrayList() } += "$src\n    нам:    $said\n    другим: $out" }
                val a = words(said); val b = words(out)
                // пробелы и дефисы - наши хитрости для модели ("зан+ей", "штото"), различаться может и написание
                val x = a.joinToString("").replace("-", ""); val y = b.joinToString("").replace("-", "")
                if (Math.abs(x.length - y.length) > 2 + a.count { it.length < 3 }) bad("длина")
                out.firstOrNull { !it.isWhitespace() && it !in "+,.;:!?…–—-()«»\"'’„“”" && it.lowercaseChar() !in 'а'..'я' && it.lowercaseChar() != 'ё' }?.let { bad("знак ${if (it.isDigit()) "цифра" else if (it.lowercaseChar() in 'a'..'z') "латиница" else "U+%04X %s".format(it.code, it)}") }
                Regex("\\+(?![аеёиоуыэюяАЕЁИОУЫЭЮЯ])").find(out)?.let { bad("плюс не перед гласной") }
                Regex("[а-яёА-ЯЁ]*\\+[а-яё]*\\+[а-яё]*").find(out)?.let { bad("два ударения в слове") }
            }
        }
        File(TestData.root(), "app/build/foreign_books.txt").writeText("кусков $n, знаков $chars, ${ns / 1_000_000} мс\n" + kinds.entries.sortedBy { -it.value.size }.joinToString("\n") { (k, v) -> "== $k: ${v.size}\n" + v.take(25).joinToString("\n") })
    }
}
