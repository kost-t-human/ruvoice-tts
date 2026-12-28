package ru.kost.ruvoice.library

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.util.Log
import ru.kost.ruvoice.SileroModels
import java.io.File

/** Описания книг для поиска, на диске: на тысячах книг это десятки мегабайт. Ключ - [LibBook.file], текст - как его сравнивает [LibRules.plain].
 * Не прочлось или нет места - поиск идет без описаний. Не на главном потоке. */
class LibAbout(private val file: File) {
    private var db: SQLiteDatabase? = null
    /** Файл начат заново: описаний, которые в нем были, больше нет. Так до [again]. */
    fun lost(): Boolean = use(false) { it.version == 0 }
    /** Книги записаны непрочитанными, их описания соберутся. */
    fun again() = use(Unit) { it.version = 1 }
    // испорченный файл Android закрывает и удаляет сам, дальше начинаем новый
    @Synchronized private fun <T> use(none: T, f: (SQLiteDatabase) -> T): T = try {
        f(db?.takeIf { it.isOpen } ?: SQLiteDatabase.openOrCreateDatabase(file, null).also {
            it.execSQL("CREATE TABLE IF NOT EXISTS about(file TEXT PRIMARY KEY, text TEXT NOT NULL)")
            db = it
        })
    } catch (e: RuntimeException) {
        // базу, испорченную посреди записи, Android закрыл сам, и о конце записи она говорит IllegalStateException
        if (e !is SQLiteException && e !is IllegalStateException) throw e
        Log.e(SileroModels.TAG, "библиотека: описания: ${e.javaClass.simpleName}"); none
    }

    private fun change(sql: String, rows: List<Array<String>>) { if (rows.isNotEmpty()) use(Unit) { d ->
        d.beginTransaction()
        try { d.compileStatement(sql).use { s -> for (r in rows) { s.bindAllArgsAsStrings(r); s.executeUpdateDelete() } }; d.setTransactionSuccessful() } finally { d.endTransaction() }
    } }

    /** Записать описания [all], пустое - убрать. */
    fun put(all: Map<String, String>) {
        drop(all.filterValues { it.isBlank() }.keys)
        change("INSERT OR REPLACE INTO about VALUES(?, ?)", all.filterValues { it.isNotBlank() }.map { (k, v) -> arrayOf(k, LibRules.plain(v)) })
    }
    fun drop(files: Set<String>) = change("DELETE FROM about WHERE file = ?", files.map { arrayOf(it) })
    /** Книги, в чьем описании есть [word], уже приведенное [LibRules.plain]. instr, а не LIKE: тому "%" - любые знаки, а кириллицу он различает по регистру. */
    fun with(word: String): Set<String> = use(emptySet()) { d -> d.rawQuery("SELECT file FROM about WHERE instr(text, ?) > 0", arrayOf(word)).use { c -> HashSet<String>().also { while (c.moveToNext()) it += c.getString(0) } } }
    @Synchronized fun close() { db?.close(); db = null }
}
