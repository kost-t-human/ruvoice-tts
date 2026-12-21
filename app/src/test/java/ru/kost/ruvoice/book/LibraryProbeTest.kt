package ru.kost.ruvoice.book

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** Прогон разбора по папке с настоящими книгами, по одной книге в памяти. Без свойства пропускается:
 *  ./gradlew :app:testFullDebugUnitTest --tests '*LibraryProbeTest' -Druvoice.library=<папка> -Druvoice.library.out=<файл.tsv>
 *  Две таблицы (до и после правки разбора) сравниваются по строкам: имя, ошибка, главы, знаки, сноски, ссылки, картинки, из них украшения. */
class LibraryProbeTest {
    @Test fun probe() {
        val dir = System.getProperty("ruvoice.library")
        assumeTrue("нет -Druvoice.library", dir != null)
        val root = File(dir!!)
        File(System.getProperty("ruvoice.library.out") ?: "library.tsv").printWriter().use { out ->
            out.println("file\terror\tchapters\tchars\tnotes\tnoteRefs\timages\tsilentImages")
            root.walk().filter { it.isFile && it.extension.lowercase() in setOf("fb2", "epub", "txt", "zip") }.sorted().forEach { f ->
                val row = try {
                    val d = BookParser.parse(f.readBytes(), f.name); val ps = d.chapters.flatMap { it.paras }
                    listOf("", d.chapters.size, ps.sumOf { it.text.length }, d.notes.size, ps.sumOf { it.notes.size }, d.images.size, d.images.values.count { it.decorative })
                } catch (e: Throwable) { listOf("$e".replace(Regex("\\s+"), " "), 0, 0, 0, 0, 0) }
                out.println((listOf(f.relativeTo(root).path) + row).joinToString("\t"))
            }
        }
    }
}
