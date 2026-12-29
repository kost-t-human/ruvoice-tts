package ru.kost.ruvoice.library

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import java.io.File

/** Папки из [TestDocs] и пустой индекс в кэше: настоящие папки и индекс человека не трогаются. */
class Docs(private val ctx: Context) {
    private val index = File(ctx.cacheDir, "test-library.txt")
    private fun call(m: String, arg: String? = null, x: Bundle? = null) = ctx.contentResolver.call(Uri.parse("content://ru.kost.ruvoice.test.control"), m, arg, x)!!
    private val granted get() = ctx.contentResolver.persistedUriPermissions.map { it.uri }.filter { it.authority == AUTHORITY }
    val rights get() = granted.map { DocumentsContract.getTreeDocumentId(it) }.sorted()

    /** Файл индекса есть, но пустой: без него папки собрались бы из прав, а среди них настоящие. */
    fun start() { call("clear"); index.writeText(LibIndex().text()); Library.resetForTest(index) }
    fun finish() {
        Library.resetForTest(null)
        for (f in listOf(Intent.FLAG_GRANT_READ_URI_PERMISSION, Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
            granted.forEach { try { ctx.contentResolver.releasePersistableUriPermission(it, f) } catch (e: SecurityException) { } }
        call("clear"); index.delete()
    }
    /** Процесс умер и поднялся: индекс с диска. */
    fun restart() = Library.resetForTest(index)
    fun loseIndex() { index.delete(); restart() }

    fun write(path: String, text: String) { call("write", path, Bundle().apply { putByteArray("bytes", text.toByteArray()) }) }
    fun age(path: String, at: Long) { call("age", path, Bundle().apply { putLong("at", at) }) }
    fun many(dir: String, n: Int, text: String) { call("many", dir, Bundle().apply { putInt("n", n); putString("text", text) }) }
    fun delete(path: String) { call("delete", path) }
    fun card(there: Boolean) { call("down", null, Bundle().apply { putBoolean("on", !there) }) }
    /** Папка с именем [name] не читается; null - читаются все. */
    fun shut(name: String?) { call("shut", name) }
    /** Списки папок пусты и помечены как неполные. */
    fun loading(on: Boolean) { call("loading", null, Bundle().apply { putBoolean("on", on) }) }
    /** Провайдер без переименования. */
    fun plain(on: Boolean) { call("plain", null, Bundle().apply { putBoolean("on", on) }) }
    /** Временный файл записать дают, а заменить им прежний нет: тот обрезан. */
    fun stuck(on: Boolean) { call("stuck", null, Bundle().apply { putBoolean("on", on) }) }
    fun slow(ms: Long) { call("slow", null, Bundle().apply { putLong("ms", ms) }) }
    fun lag(ms: Long) { call("lag", null, Bundle().apply { putLong("ms", ms) }) }
    fun files(dir: String): List<String> = call("files", dir).getStringArray("names").orEmpty().sorted()
    fun read(path: String) = String(call("read", path).getByteArray("bytes")!!)
    fun revoke(id: String) { call("revoke", id) }
    val queries get() = call("queries").getInt("n")
    /** Что вернуло бы системное окно, когда выбрали папку [id]. */
    fun pick(id: String): Uri { call("grant", id); return DocumentsContract.buildTreeDocumentUri(AUTHORITY, id) }
    /** То же для записи: папка [id] или новый файл [id]; [read] false - читать не дают. */
    fun pickToWrite(id: String, tree: Boolean, read: Boolean = true): Uri = (if (tree) DocumentsContract.buildTreeDocumentUri(AUTHORITY, id) else DocumentsContract.buildDocumentUri(AUTHORITY, id))
        .also { call("grantWrite", null, Bundle().apply { putParcelable("uri", it); putBoolean("tree", tree); putBoolean("read", read) }) }

    companion object {
        /** Библиотека, какая есть у одного человека: книг столько же, серии по семь книг. */
        const val BIG = 4466
        fun big(text: String = "Поздним вечером смотритель запер ворота.") = fb2("Книга NN", "Автор PP", text, "<sequence name=\"Серия PP\" number=\"NN\"/>")
        const val AUTHORITY = "ru.kost.ruvoice.test.docs"
        fun fb2(title: String, author: String = "Петров", text: String = "Поздним вечером смотритель запер ворота.", series: String = "", about: String = "") = "<?xml version=\"1.0\" encoding=\"utf-8\"?><FictionBook><description><title-info>" +
            "<author><last-name>$author</last-name></author><book-title>$title</book-title><lang>ru</lang>$series<annotation>$about</annotation></title-info></description><body><section><p>$text</p></section></body></FictionBook>"
    }
}
