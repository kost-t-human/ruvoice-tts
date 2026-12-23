package ru.kost.ruvoice.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import androidx.core.content.ContextCompat
import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import ru.kost.ruvoice.R
import ru.kost.ruvoice.Speaker
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.audio.AacFile
import ru.kost.ruvoice.book.BookDoc
import kotlin.concurrent.thread

enum class RecordSplit { ONE, CHAPTERS }
/** Что записать. [chapters] - индексы doc.toc, пустые главы (заголовок части без текста) пропускаются. [target] - файл из
 * CreateDocument ([RecordSplit.ONE], и для одной главы) или папка из OpenDocumentTree ([RecordSplit.CHAPTERS]: внутри
 * создается папка с названием книги). [title] - название для уведомления, "" - взять из книги. [kbps] - качество из [AacFile.KBPS]; не
 * потянет телефон - запишется ближайшее ниже. */
data class RecordRequest(val uri: String, val chapters: IntRange, val split: RecordSplit, val tempo: Float, val target: Uri, val title: String = "", val kbps: Int = AacFile.USUAL)
sealed interface RecordState {
    object Idle : RecordState
    /** [chapter] - название главы, "" - без названия или книга еще открывается; [waiting] - ждет, пока книгу читают вслух. */
    data class Running(val request: RecordRequest, val percent: Int, val chapter: String, val waiting: Boolean) : RecordState
    /** Записано файлов: [files]; [skipped] - предложений, которые не вышло синтезировать: их в записи нет. */
    data class Done(val request: RecordRequest, val files: Int, val skipped: Int = 0) : RecordState
    /** Встала, но записанное цело: до [percent] и главы [chapter], готовых глав в папке [files]. [reason] null - остановил человек или
     * умер процесс. Держится, пока запись не продолжат, не сохранят как есть или не удалят. */
    data class Stopped(val request: RecordRequest, val percent: Int, val chapter: String, val files: Int, val reason: RecordError?) : RecordState
    /** Не вышло, и продолжать нечего. [files] - сколько готовых глав осталось в папке. */
    data class Failed(val request: RecordRequest, val reason: RecordError, val files: Int) : RecordState
}
/** [TIME] - вышло время, которое Android 15 дает службе в фоне. [BUSY] - файл выбрали пустым, а к концу записи в нем чужое или
 * его не прочитать: он не тронут, запись осталась в приложении. [CHANGED] - книга уже другая, дописывать нельзя. */
enum class RecordError { NO_SPACE, NO_VOICE, NO_ACCESS, BUSY, CHANGED, TIME, OTHER }

/** Запись книги в аудиофайл (m4a), одна за раз. [start] и [cancel] - с главного потока. */
object BookRecording {
    private val live = MutableLiveData<RecordState>(RecordState.Idle)
    /** Отмена возвращает [RecordState.Idle], если еще ничего не записано; Done и Failed держатся до следующей записи или смерти
     * процесса, а [RecordState.Stopped] ее переживает ([recall]). */
    val state: LiveData<RecordState> get() = live

    /** Идет запись - ничего не делает. Право на target берет себе само. Новая стирает незаконченную. */
    fun start(ctx: Context, r: RecordRequest, mode: RecordMode = RecordMode.NEW) {
        if (running) return
        val app = ctx.applicationContext
        val s = (live.value as? RecordState.Stopped)?.takeIf { mode != RecordMode.NEW }
        live.value = RecordState.Running(r, s?.percent ?: 0, s?.chapter.orEmpty(), false)
        job = BookRecorder(app, r, PlayerService.doc(r.uri), voice(app, r.uri), mode) { live.postValue(it) }
        try { ContextCompat.startForegroundService(app, Intent(app, RecordService::class.java)) }
        catch (e: IllegalStateException) { job!!.expire(RecordError.OTHER); run {} }   // из фона не поднять, но пустой файл убрать
    }
    fun cancel(ctx: Context) { job?.cancel() }
    /** Удалить незаконченную запись; готовые главы остаются. */
    fun discard(ctx: Context) {
        if (running) return
        val app = ctx.applicationContext
        live.value = RecordState.Idle; RecordService.forget(app)
        thread(name = "record-discard") { BookRecorder.discard(app) }
    }
    /** Процесс умер посреди записи: убрать недописанное, а если записанное цело - сказать о нем. Не на главном потоке. */
    internal fun recall(app: Context) {
        val log = BookRecorder.cleanStale(app) ?: return
        Handler(Looper.getMainLooper()).post { if (live.value === RecordState.Idle) live.value = BookRecorder.stopped(log, null) }
    }

    /** Главный поток. */
    internal var job: BookRecorder? = null; private set
    internal val running get() = live.value is RecordState.Running
    /** Запись на своем потоке; [done] - на главном, когда [state] уже сменилось. */
    internal fun run(done: (RecordState) -> Unit) {
        val j = job!!
        thread(name = "record") { val end = j.run(); Handler(Looper.getMainLooper()).post { job = null; live.value = end; done(end) } }
    }

    /** Голос книги [uri] на начало записи: посреди нее не меняется. */
    internal fun voice(app: Context, uri: String): String? {
        // у открытой - из памяти: на диск выбранный голос пишется в фоне
        val own = if (PlayerService.doc(uri) != null) PlayerService.ownVoice else PlayerService.store(app).get(uri)?.voice.orEmpty()
        return PlayerRules.voice(own, PlayerPrefs(app).voice) { Voices.known(app, it) } ?: Voices.currentName(app)
    }

    /** Можно ли делиться записью, решает лицензия голоса [voice]; "" - неизвестна. */
    fun license(ctx: Context, voice: String?): String {
        val pack = Voices.packOf(ctx, voice.orEmpty())
        if (pack == null || pack.id == Speaker.RU_PACK) return ctx.getString(R.string.rec_license_silero)
        return if (pack.license.isBlank()) "" else ctx.getString(R.string.rec_license, pack.license)
    }

    /** Папка, с которой начать следующий выбор места: сама [target] ([tree]) или та, где лежит этот файл. null - не узнать. */
    internal fun placeOf(target: Uri, tree: Boolean): Uri? = try {
        DocumentsContract.buildDocumentUri(target.authority, if (tree) DocumentsContract.getTreeDocumentId(target) else folderId(target.authority, DocumentsContract.getDocumentId(target)))
    } catch (e: IllegalArgumentException) { null }
    /** Папка файла [id]. Из имени она видна только у памяти телефона и карты ("primary:Книги/Мост.m4a"), у остальных остается сам файл:
     * его папку системное окно находит само. */
    internal fun folderId(authority: String?, id: String): String =
        if (authority != "com.android.externalstorage.documents" || ':' !in id) id else if ('/' in id) id.substringBeforeLast('/') else id.substringBefore(':') + ":"

    /** Имя файла с ".m4a": глава [chapter] (индекс doc.toc) с номером впереди, null - вся книга. */
    fun fileName(doc: BookDoc, chapter: Int?): String {
        if (chapter == null) return "${folderName(doc.title, doc.author)}.m4a"
        // номера, как в оглавлении: пустых глав там нет
        val real = doc.toc.indices.filter { doc.toc[it].paras.isNotEmpty() }
        val n = real.count { it <= chapter }.toString().padStart(maxOf(2, real.size.toString().length), '0')
        return "$n ${clean(doc.toc[chapter].title)}".trim() + ".m4a"
    }
    internal fun folderName(title: String, author: String = ""): String = clean(title).ifEmpty { clean(author) }.ifEmpty { "book" }

    private val BAD = Regex("[\\p{Cc}\\p{Z}\\\\/:*?\"<>|]+")
    /** До 80 знаков: и по три байта на знак имя с номером укладывается в 255 байт. Точку в конце FAT теряет, в начале она прячет файл. */
    private fun clean(s: String): String = PlayerRules.words(s.replace(BAD, " ").trim(' ', '.'), 0, 80).trimEnd { it.isHighSurrogate() || it in " ." }

    /** Сколько выйдет: мс звука и байт файлов. Прикидка по числу знаков. */
    fun estimate(doc: BookDoc, chapters: IntRange, tempo: Float, kbps: Int = AacFile.USUAL): Pair<Long, Long> {
        val chars = spans(doc, chapters).sumOf { it.until - it.from }
        return ms(chars, tempo) to bytes(chars, tempo, kbps)
    }
    private fun ms(chars: Int, tempo: Float) = (chars * 60_000L / (ReadSpeed.GUESS * tempo)).toLong()
    internal fun bytes(chars: Int, tempo: Float, kbps: Int) = ms(chars, tempo) * AacFile.bytesPerS(kbps) / 1000

    /** Глава [chapter] (индекс doc.toc) в книге: с [from] до [until]. */
    internal class Span(val chapter: Int, val from: Int, val until: Int)
    internal fun spans(doc: BookDoc, chapters: IntRange): List<Span> = chapters.filter { doc.toc.getOrNull(it)?.paras?.isNotEmpty() == true }
        .map { i -> doc.toc[i].start.let { Span(i, it, doc.nextChapterStart(it) ?: doc.length) } }
}
