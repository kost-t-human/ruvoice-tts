package ru.kost.ruvoice.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ArchiveTreeTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun walksFolders() {
        // общая папка не показывается, архив с одной книгой - книга, с несколькими - папка
        val t = ArchiveTree(listOf("Все/Лем/Эдем.fb2", "Все/Лем/Соло/1.fb2", "Все/Том.zip!/а.fb2", "Все/Том.zip!/б.fb2", "Все/Мост.fb2.zip!/Мост.fb2", "Все/Ура!/в.fb2"))
        assertEquals(listOf("Все"), t.root); assertFalse(t.flat)
        assertEquals(mapOf("Лем" to 2, "Том.zip" to 2, "Ура!" to 1), t.folders(t.root))
        assertEquals(listOf(4), t.books(t.root)); assertEquals(listOf(0), t.books(listOf("Все", "Лем"))); assertEquals(listOf(0, 1), t.under(listOf("Все", "Лем")))
        assertEquals(listOf("Лем", "Соло", "1.fb2"), t.target(1, t.root)); assertEquals(listOf("Соло", "1.fb2"), t.target(1, listOf("Все", "Лем")))
        assertEquals(listOf("Мост.fb2"), t.target(4, t.root))
        assertTrue(ArchiveTree(listOf("а.fb2", "б.zip!/б.fb2")).flat); assertTrue(ArchiveTree(listOf("Том/а.fb2", "Том/б.fb2")).flat)
    }

    @Test fun namesFitThePhone() {
        assertEquals("а_б_.fb2", ArchiveTree.clean("а:б?.fb2")); assertEquals("_", ArchiveTree.clean(" .. ")); assertEquals("Том", ArchiveTree.clean("Том. "))
        val long = ArchiveTree.clean("Ж".repeat(300) + ".epub"); assertTrue(long.endsWith("Ж.epub")); assertTrue(long.toByteArray().size <= 200)
        // из архива не выйти наружу
        assertEquals(listOf("etc", "а.fb2"), ArchiveTree(listOf("../../etc/а.fb2", "б.fb2")).target(0, emptyList()))
    }

    private fun zip(vararg f: Pair<String, ByteArray>) = ByteArrayOutputStream().also { o -> ZipOutputStream(o).use { z -> for ((n, b) in f) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } } }.toByteArray()

    @Test fun readsEachInTurn() {
        fun b(s: String) = "<FictionBook>$s</FictionBook>".toByteArray()
        val f = tmp.newFile("a.zip").apply { writeBytes(zip("Ура!/1.fb2" to b("1"), "1.fb2" to b("корень"), "т.zip" to zip("1.fb2" to b("т1"), "вн.zip" to zip("1.fb2" to b("вн1"), "2.fb2" to b("вн2")), "2.fb2" to b("т2")))) }
        val paths = listOf("Ура!/1.fb2", "1.fb2", "т.zip!/1.fb2", "т.zip!/вн.zip!/1.fb2", "т.zip!/вн.zip!/2.fb2", "т.zip!/2.fb2", "нет.fb2", "1.fb2")
        assertTrue(BookZip(f).use { BookFormats.list(it) }.items.map { it.path }.containsAll(paths.minus("нет.fb2")))
        val dir = tmp.newFolder(); val got = ArrayList<String?>()
        BookOpen.each(f, paths, dir) { _, x -> got += x?.let { (z, e) -> String(z.read(e)).removePrefix("<FictionBook>").removeSuffix("</FictionBook>") } }
        assertEquals(listOf("1", "корень", "т1", "вн1", "вн2", "т2", null, "корень"), got); assertEquals("времянки", 0, dir.list()!!.size)
    }
}
