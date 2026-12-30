package ru.kost.ruvoice.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import android.util.Log
import androidx.annotation.VisibleForTesting
import ru.kost.ruvoice.AccentBatch
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.book.BookCache
import ru.kost.ruvoice.book.BookChoice
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookError
import ru.kost.ruvoice.book.BookFormats
import ru.kost.ruvoice.book.BookImageSource
import ru.kost.ruvoice.book.BookOpen
import ru.kost.ruvoice.book.BookZip
import ru.kost.ruvoice.book.HeadLike
import ru.kost.ruvoice.book.checkStop
import ru.kost.ruvoice.library.LibRules
import java.io.Closeable
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** Открытая книга: [uri] - постоянный (его и хранить), [content] - хеш файла (по нему видно, что по тому же uri уже
 * другая книга), [images] - картинки, null у книги без них. [damaged] - файл испорчен, прочлось не все; про книгу из кэша
 * уже говорили, как и про [gap] - скольких глав из скольких в файле нет. [name] - имя файла. [updated] - файл сменился на новую версию той же книги, и об этом еще не сказано. */
class LoadedBook(val uri: Uri, val content: String, val doc: BookDoc, val images: BookImageSource?, private val tmp: File?,
                 var damaged: Boolean = false, val name: String = "", var updated: Boolean = false, var gap: Pair<Int, Int>? = null,
                 /** Разбор оборвался: конца книги нет, и в другой раз она прочтется дальше. */ val cut: Boolean = false) : Closeable {
    override fun close() { images?.close(); tmp?.delete() }
}

/** Книга, которая прочлась не вся. [short] - файл недокачан или разбор оборвался ([cut]), а не страницы целого PDF не прочлись. */
class Partial(val uri: String, val name: String, val doc: BookDoc, val content: String, val short: Boolean, val cut: Boolean)

/** Файлы книг. Не на главном потоке: копирует, читает и разбирает книгу. */
object BookFiles {
    /** Открыть книгу. Своя копия из filesDir/books (открытие из списка последних книг) читается на месте. Для чужого uri
     * берется persistable-право, а если его не дали (Telegram, почта, file://), книга копируется в
     * filesDir/books/<sha1(uri)>.<расш>, каждый раз: по тому же uri может лежать уже другая. Хеш, разбор и картинки -
     * с одного снимка файла (файл из папки библиотеки не копируется: его читают по праву на папку); копию он заменяет, только когда разобрался, битый файл прежнюю книгу не портит.
     * [title] - название из списка последних книг: у копии txt имя файла - хеш, а название txt берется из имени.
     * [pick] - какую книгу достать из архива [source] ([BookChoice], BookFormats.Item.path): она становится своей копией.
     * [refuse] - книга прочлась не вся ([BookDoc.torn]): спросить, не открывать ли ее, пока прежняя копия цела. */
    fun load(ctx: Context, source: Uri, title: String?, pick: String? = null, refuse: (Partial) -> Boolean = { false }): LoadedBook {
        val own = if (pick == null) own(ctx, source) else null
        val name = pick ?: own?.takeIf { title != null }?.let { "$title.${it.extension}" } ?: name(ctx, source)
        val had = ctx.contentResolver.persistedUriPermissions.any { it.uri == source }
        val stays = pick == null && (own != null || persist(ctx, source))
        // книга из списка не менялась: одно чтение, снимок ради картинок не нужен
        var read: Pair<String, BookDoc>? = null
        if (own == null && stays && title != null && BookCache.has(cacheDir(ctx), source.toString())) {
            val content = content(ctx, source)
            val doc = BookCache.read(BookCache.file(cacheDir(ctx), source.toString(), content))
            if (doc != null && doc.images.isEmpty() && !doc.torn) return LoadedBook(source, content, headed(ctx, source, content, doc), null, null, name = name)
            read = doc?.let { content to it }
        }
        // отменили - ее же могут открыть снова, а отданное право второй раз не берется
        fun giveBack(e: Throwable) { if (own == null && stays && !had && e !is InterruptedException && !Thread.currentThread().isInterrupted) release(ctx, source) }
        val snap = own ?: try { BookZip.temp("book", TMP, dir(ctx).apply { mkdirs() }) } catch (e: BookError) { giveBack(e); throw e }
        try {
            val torn = pick != null && extract(ctx, source, pick, snap)
            val content = if (own != null || pick != null) hash(snap.inputStream(), null) else hash(input(ctx, source), snap.outputStream())
            val dst = if (stays) snap else copy(ctx, source.toString() + pick?.let { "!/$it" }.orEmpty(), name)
            val uri = if (stays) source else Uri.fromFile(dst)
            val cache = BookCache.file(cacheDir(ctx), uri.toString(), content)
            val cached = read?.takeIf { it.first == content }?.second ?: BookCache.read(cache)
            val mine = OwnText.mine(uri.toString())
            val opened = if (cached == null && !mine) BookOpen.open(snap, name, BookOpen.words(ctx), pdf = BookOpen.pdf(ctx)) else null
            val doc = cached ?: opened?.doc ?: OwnText.doc(snap.readBytes(), title.orEmpty())
            if (mine && doc.length == 0) throw BookError(BookError.Reason.EMPTY)
            if (cached == null) doc.torn = opened != null && (opened.damaged || opened.draft || torn) else if (torn) doc.torn = true
            // недокачанный файл под тем же uri целую копию той же книги не заменяет. Черновик сам по себе файлу не в укор: сбились мы. И у PDF
            // непрочитанные страницы бывают у целого файла, а тому, что недокачан, не хватает конца
            val short = torn || (opened?.damaged ?: doc.torn) && !BookOpen.wholePdf(snap)
            if (snap != dst && short && dst.exists() && keepsOld(ctx, uri, dst, content, doc, name)) throw BookError(BookError.Reason.DAMAGED, "прежняя копия целее")
            if (doc.torn && refuse(Partial("$uri", name, doc, content, short || opened?.draft == true, opened?.draft == true))) throw BookError(BookError.Reason.DAMAGED, "прочлась не вся")
            if (snap != dst && !snap.renameTo(dst)) throw IOException("rename ${snap.path}")
            if (cached == null && opened?.draft != true) runCatching { BookCache.put(cache, doc) }.onFailure { Log.w(SileroModels.TAG, "кэш книги не записан", it) }
            val ready = headed(ctx, uri, content, doc)
            val images = if (doc.images.isEmpty()) null else try { BookImageSource(dst) } catch (e: IOException) { null }
            // снимок чужой книги нужен только картинкам
            val tmp = dst.takeIf { own == null && stays }
            if (images == null) tmp?.delete()
            return LoadedBook(uri, content, ready, images, tmp, torn || opened?.damaged == true, name, gap = opened?.gap, cut = opened?.draft == true)
        } catch (e: Throwable) {
            val full = e is IOException && e !is FileNotFoundException && PlayerService.full(ctx, e)   // пока снимок занимает место
            if (own == null) snap.delete()
            giveBack(e)
            throw if (e is BookChoice && pick != null) BookChoice(BookFormats.inside(pick, e.books))   // "Книга.epub", а в ней опять архив
                else if (full) BookError(BookError.Reason.NO_SPACE, "copy", e) else e
        }
    }

    /** Книга с главами, как их поделил человек. Счет ходов по всей книге - тоже здесь, а не на главном потоке.
     * Ту же книгу под новым адресом узнаем по содержимому, как [PlayerRules.open]. */
    private fun headed(ctx: Context, uri: Uri, content: String, doc: BookDoc) = PlayerService.store(ctx).all().let { all ->
        HeadLike.apply(doc, (all.firstOrNull { it.content == content } ?: all.firstOrNull { it.uri == "$uri" })?.heads.orEmpty()).also { it.chess } }

    /** Своя копия [dst] нужнее обрезка [doc]: та же книга, и текста в ней не меньше. Какой она прочлась, помнит кэш, а забыл -
     * читаем ее еще раз: по длине файла не судим, обрезок с большой обложкой тяжелее целой книги.
     * У обрезанного epub название часто только из имени файла [name]: тогда книгу считаем той же. */
    private fun keepsOld(ctx: Context, uri: Uri, dst: File, content: String, doc: BookDoc, name: String): Boolean {
        val had = hash(dst.inputStream(), null); if (had == content) return false
        fun same(old: BookDoc) = !PlayerRules.named(doc, name) || PlayerRules.sameName(old.title, old.author, doc)
        val old = BookCache.read(BookCache.file(cacheDir(ctx), uri.toString(), had)) ?: try {
            val b = BookOpen.open(dst, name, BookOpen.words(ctx), pdf = BookOpen.pdf(ctx))
            if (b.draft) return same(b.doc)   // прочлась не до конца по нашей вине: какой она длины, не знаем
            b.doc.apply { torn = b.damaged }
        } catch (e: BookError) { return true }   // копией она стала, только прочтясь: сбились мы (память, место, процесс PDF), а не она
        return same(old) && (old.length > doc.length || old.length == doc.length && !old.torn)
    }

    private fun copy(ctx: Context, source: String, name: String) = File(dir(ctx), "${hex(sha1().digest(source.toByteArray()))}.${extension(name)}")

    /** Оставить файл [source] за собой, не разбирая: взять постоянное право, а не дали - скопировать. [name] - имя файла. Копия
     * названа по содержимому: прежнюю, под тем же uri, она не заменяет, на ту смотрит запись в списке. [took] - что взято,
     * сразу же: дальше может быть исключение. */
    fun keep(ctx: Context, source: Uri, name: String, took: (String) -> Unit): PlayerRules.Picked {
        if (own(ctx, source) != null) return PlayerRules.Picked(source.toString(), name, content(ctx, source))
        if (persist(ctx, source)) { if (!inFolder(ctx, source)) took(source.toString()); return PlayerRules.Picked(source.toString(), name, content(ctx, source)) }
        val snap = File.createTempFile("book", TMP, dir(ctx).apply { mkdirs() })
        try {
            val content = hash(input(ctx, source), snap.outputStream()); val dst = File(dir(ctx), "$content.${extension(name)}")
            val uri = Uri.fromFile(dst).toString()
            if (!dst.exists() && !snap.renameTo(dst)) throw IOException("rename ${snap.path}")
            took(uri)   // после rename: до него уборка другой пачки нашла бы пустое место и забыла о копии
            return PlayerRules.Picked(uri, name, content)
        } finally { snap.delete() }
    }

    /** Книга [path] из архива [source] в файл [to]; true - запись в архиве испорчена. */
    private fun extract(ctx: Context, source: Uri, path: String, to: File): Boolean {
        val zip = BookZip.temp("book", TMP, dir(ctx))
        try { hash(input(ctx, source), zip.outputStream()); return BookOpen.extract(zip, path, to) } finally { zip.delete() }
    }

    /** Положить свой текст к копиям книг; тот же текст - тот же файл. */
    fun addText(ctx: Context, text: String): Uri {
        val bytes = text.toByteArray()
        val f = File(dir(ctx).apply { mkdirs() }, OwnText.name(hex(sha1().digest(bytes))))
        if (!f.exists()) {
            val tmp = File.createTempFile("book", TMP, f.parentFile)
            try { tmp.writeBytes(bytes); if (!tmp.renameTo(f)) throw IOException("rename ${tmp.path}") }
            catch (e: IOException) { tmp.delete(); throw e }
        }
        return Uri.fromFile(f)
    }

    /** Снимки, оставшиеся после смерти процесса. Нынешние не трогать: в это время может копироваться пачка. */
    fun cleanup(ctx: Context) { dir(ctx).listFiles { f -> f.name.startsWith("book") && f.name.endsWith(TMP) && f.lastModified() < born }?.forEach { it.delete() } }
    private val born = System.currentTimeMillis() - 2000   // время файла бывает с точностью до секунд

    /** Что уже за нами: uri с постоянным правом и свои копии. */
    fun held(ctx: Context): Set<String> = ctx.contentResolver.persistedUriPermissions.map { it.uri.toString() }.toSet() +
        dir(ctx).listFiles().orEmpty().map { Uri.fromFile(it).toString() }

    /** Документ из выбранной папки ([ru.kost.ruvoice.library.Library]), право на нее еще есть. */
    private fun inFolder(ctx: Context, uri: Uri): Boolean = LibRules.tree(uri.toString())?.let { t -> ctx.contentResolver.persistedUriPermissions.any { it.isReadPermission && it.uri.toString() == t } } == true

    /** Сколько постоянных прав еще можно взять: сверх предела система молча отбирает самые старые, а это папка библиотеки и общая папка мест. */
    fun room(ctx: Context): Int = (roomForTest ?: if (Build.VERSION.SDK_INT >= 30) 512 else 128) - SPARE_RIGHTS - ctx.contentResolver.persistedUriPermissions.size
    private const val SPARE_RIGHTS = 40
    /** Предел прав вместо настоящего. */
    @VisibleForTesting @Volatile var roomForTest: Int? = null

    /** Право читать uri и после перезапуска; false - не дали или прав уже слишком много. На файл из папки своего права не дают, есть право на папку. */
    private fun persist(ctx: Context, uri: Uri): Boolean = inFolder(ctx, uri) || uri.scheme == "content" && (room(ctx) > 0 || ctx.contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }) && try {
        ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); true
    } catch (e: SecurityException) { false } catch (e: IllegalArgumentException) { false }
    private fun release(ctx: Context, uri: Uri) {
        if (inFolder(ctx, uri) || AccentBatch.keeps(ctx, "$uri")) return   // право на папку отдает только Library.remove
        try { ctx.contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: SecurityException) { }
    }

    /** Хеш содержимого книги. */
    fun content(ctx: Context, uri: Uri): String = hash(input(ctx, uri), null)

    /** Книгу убрали из списка: удалить ее копию и кэш или отдать право на uri. Исходный файл не трогается. */
    fun delete(ctx: Context, uri: Uri) {
        dropCache(ctx, uri)
        own(ctx, uri)?.let { it.delete(); return }
        release(ctx, uri)
    }

    fun dropCache(ctx: Context, uri: Uri) = BookCache.delete(cacheDir(ctx), uri.toString())

    /** Картинка книги для карточки в шторке, когда книга закрыта; уходит вместе с кэшем книги. */
    fun art(ctx: Context, uri: Uri) = BookCache.art(cacheDir(ctx), uri.toString())

    internal fun dir(ctx: Context) = File(ctx.filesDir, "books")
    private fun cacheDir(ctx: Context) = File(ctx.cacheDir, "books")

    /** Файл своей копии или null, если uri не из filesDir/books/. */
    private fun own(ctx: Context, uri: Uri): File? =
        uri.takeIf { it.scheme == "file" }?.path?.let(::File)?.takeIf { it.canonicalFile.parentFile == dir(ctx).canonicalFile }

    internal fun input(ctx: Context, uri: Uri): InputStream = try { ctx.contentResolver.openInputStream(uri) ?: throw IOException("open $uri") }
        // файла в папке больше нет: система не смогла проверить, что он в ней лежит
        catch (e: IllegalArgumentException) { throw if (LibRules.tree(uri.toString()) == null) e else FileNotFoundException() }
    /** Имя файла, как его показывает телефон. */
    fun name(ctx: Context, uri: Uri): String = column(ctx, uri, OpenableColumns.DISPLAY_NAME) ?: uri.lastPathSegment ?: ""
    /** Сколько байт в файле, 0 - телефон не сказал. */
    fun size(ctx: Context, uri: Uri): Long = if (uri.scheme == "file") File(uri.path!!).length() else column(ctx, uri, OpenableColumns.SIZE)?.toLongOrNull() ?: 0
    private fun column(ctx: Context, uri: Uri, name: String): String? = if (uri.scheme != "content") null else try {
        ctx.contentResolver.query(uri, null, null, null, null)?.use { c -> c.getColumnIndex(name).takeIf { it >= 0 && c.moveToFirst() }?.let(c::getString) }
    } catch (e: Exception) { null }

    private fun extension(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return if (ext.length in 1..5 && ext.all { it.isLetterOrDigit() }) ext else "bin"
    }

    private fun sha1() = MessageDigest.getInstance("SHA-1")
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    internal fun hash(b: ByteArray) = hex(sha1().digest(b))
    /** Хеш потока, заодно пишет его в [out]. Прерывается через Thread.interrupt. */
    private fun hash(i: InputStream, out: OutputStream?): String {
        val md = sha1(); val buf = ByteArray(1 shl 16)
        i.use { out.use { while (true) { checkStop(); val n = i.read(buf); if (n < 0) break; md.update(buf, 0, n); out?.write(buf, 0, n) } } }
        return hex(md.digest())
    }

    internal const val TMP = ".tmp"
}
