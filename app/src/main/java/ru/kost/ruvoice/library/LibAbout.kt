package ru.kost.ruvoice.library

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.util.Log
import ru.kost.ruvoice.SileroModels
import java.io.File

/** Описания книг для поиска и списка, на диске: на тысячах книг это десятки мегабайт. Ключ - [LibBook.file], text - как его сравнивает [LibRules.plain], raw - как в книге, одной строкой.
 * Не прочлось или нет места - поиск идет без описаний. Не на главном потоке. */
class LibAbout(private val file: File) {
    private var db: SQLiteDatabase? = null
    /** Файл начат заново: описаний, которые в нем были, больше нет. Так до [again]. */
    fun lost(): Boolean = use(false) { it.version == 0 }
    /** Книги записаны непрочитанными, их описания соберутся. */
    fun again() = use(Unit) { it.version = VERSION }
    // испорченный файл Android закрывает и удаляет сам, дальше начинаем новый
    @Synchronized private fun <T> use(none: T, f: (SQLiteDatabase) -> T): T = try {
        f(db?.takeIf { it.isOpen } ?: SQLiteDatabase.openOrCreateDatabase(file, null).also {
            // первая версия хранила одни строчные буквы: описания соберутся заново
            if (it.version in 1 until VERSION) { it.execSQL("DROP TABLE IF EXISTS about"); it.version = 0 }
            it.execSQL("CREATE TABLE IF NOT EXISTS about(file TEXT PRIMARY KEY, text TEXT NOT NULL, raw TEXT NOT NULL)")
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
        change("INSERT OR REPLACE INTO about VALUES(?, ?, ?)", all.filterValues { it.isNotBlank() }.map { (k, v) -> LibRules.line(v).let { arrayOf(k, LibRules.plain(it), it) } })
    }
    fun drop(files: Set<String>) = change("DELETE FROM about WHERE file = ?", files.map { arrayOf(it) })
    /** Книги, в чьем описании есть [word], уже приведенное [LibRules.plain]. instr, а не LIKE: тому "%" - любые знаки, а кириллицу он различает по регистру. */
    fun with(word: String): Set<String> = use(emptySet()) { d -> d.rawQuery("SELECT file FROM about WHERE instr(text, ?) > 0", arrayOf(word)).use { c -> HashSet<String>().also { while (c.moveToNext()) it += c.getString(0) } } }
    /** Куски описаний до [n] знаков по [LibBook.file]: вокруг первого из [words] (приведенных), какое в описании есть, а без него - только если
     * просят [all] - начало. true - перед куском есть еще текст.
     * ponytail: все книги разом, на 20 000 книг это мегабайты; станет тяжело - спрашивать по строкам на экране. */
    fun parts(words: List<String>, n: Int, all: Boolean): Map<String, Pair<String, Boolean>> = use(emptyMap()) { d ->
        val out = HashMap<String, Pair<String, Boolean>>()
        fun take(sql: String, vararg a: String) = d.rawQuery(sql, a).use { c -> while (c.moveToNext()) out.getOrPut(c.getString(0)) { c.getString(1) to (c.getInt(2) > 0) } }
        for (w in words) take("SELECT file, substr(raw, max(1, instr(text, ?1) - $BEFORE), $n), instr(text, ?1) > ${BEFORE + 1} FROM about WHERE instr(text, ?1) > 0", w)
        if (all) take("SELECT file, substr(raw, 1, $n), 0 FROM about")
        out
    }
    private companion object { const val VERSION = 2; const val BEFORE = 40 }
    @Synchronized fun close() { db?.close(); db = null }
}
