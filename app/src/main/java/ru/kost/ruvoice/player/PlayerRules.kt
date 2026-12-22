package ru.kost.ruvoice.player

import android.media.AudioManager
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.ParaKind

/** Решения плеера без Android: сколько отмотать, можно ли запустить чтение кнопкой, что делать с фокусом. */
object PlayerRules {
    private const val MIN = 60_000L

    /** Сколько прошло с [pausedAt] (0 - паузы не было), по обычным часам: время переживает смерть процесса. */
    fun pausedFor(pausedAt: Long, now: Long): Long = if (pausedAt == 0L) 0 else (now - pausedAt).coerceAtLeast(0)

    /** На сколько предложений отмотать при продолжении после паузы. */
    fun rewind(pausedMs: Long): Int = when {
        pausedMs < MIN -> 0
        pausedMs < 10 * MIN -> 1
        pausedMs < 60 * MIN -> 2
        else -> 3
    }

    /** Машина и колонка жмут play сами, едва подключившись: после паузы дольше 30 минут play в первые 10 с после
     * подключения не от человека. Работает, пока сервис жив: поднятый самой кнопкой подключения не видел и играет. [connectedMs]: сколько прошло с подключения аудиоустройства, null - неизвестно. */
    fun buttonMayStart(pausedMs: Long, connectedMs: Long?): Boolean =
        pausedMs <= 30 * MIN || connectedMs == null || connectedMs > 10_000

    enum class Focus { NONE, DUCK, UNDUCK, PAUSE, RESUME, STOP, TIMER_STOP }

    /** [firing]: таймер сработал, дочитывается предложение; [focusPaused]: пауза от прошлой потери фокуса. */
    fun onFocus(change: Int, playing: Boolean, firing: Boolean, focusPaused: Boolean): Focus = when (change) {
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> Focus.DUCK
        AudioManager.AUDIOFOCUS_GAIN -> if (focusPaused) Focus.RESUME else Focus.UNDUCK
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS -> when {
            firing -> Focus.TIMER_STOP
            change == AudioManager.AUDIOFOCUS_LOSS && (playing || focusPaused) -> Focus.STOP
            playing -> Focus.PAUSE
            else -> Focus.NONE
        }
        else -> Focus.NONE
    }

    /** Громкость в последнюю минуту таймера: от 1.0 к 0.1. */
    fun fade(leftMs: Long): Float = (0.1f + 0.9f * leftMs / MIN).coerceIn(0.1f, 1f)

    /** Встряхивание продолжает чтение только минуту после остановки по таймеру. [timerStoppedAt] (elapsedRealtime) null:
     * чтение встало не от таймера (пауза, фокус, наушники, конец книги) или минуту отменила команда. */
    fun shakeResumes(timerStoppedAt: Long?, now: Long): Boolean = timerStoppedAt != null && now - timerStoppedAt in 0..SHAKE_MS
    const val SHAKE_MS = MIN

    /** Начало последнего IMAGE-абзаца не позже [offset]; [starts] по возрастанию. */
    fun lastImage(starts: IntArray, offset: Int): Int? = starts.lastOrNull { it <= offset }

    /** Во сколько раз пауза после абзаца длиннее обычной. */
    fun pauseFactor(kind: ParaKind, beforeChapter: Boolean): Int = when {
        beforeChapter -> 4
        kind == ParaKind.SCENE -> 3
        kind == ParaKind.TITLE || kind == ParaKind.SUBTITLE -> 2
        else -> 1
    }

    /** Недавние места вместе с [p]: не чаще одного в минуту, кроме [always], последние [PLACES]. */
    fun addPlace(places: List<Place>, p: Place, always: Boolean = false): List<Place> =
        if (!always && places.lastOrNull()?.let { p.at - it.at in 0 until MIN } == true) places else (places + p).takeLast(PLACES)
    const val PLACES = 10

    /** Первые слова [text] с [from], целиком и не длиннее [max]. */
    fun words(text: String, from: Int, max: Int = 60): String {
        val t = text.substring(from.coerceIn(0, text.length)).trim()
        return if (t.length <= max) t else t.take(max + 1).substringBeforeLast(' ', t.take(max)).trim()
    }

    /** Запись о книге при открытии. [content] - хеш файла: другое содержимое по тому же uri - другая книга, место, метки
     * и правки прежней к ней не относятся; тот же файл, скачанный еще раз, сохраняет все. */
    fun entry(old: BookEntry?, uri: String, title: String, author: String, now: Long, content: String): BookEntry =
        if (old != null && old.content == content) old.copy(title = title, author = author, openedAt = now)
        else BookEntry(uri, title, author, 0, now, emptyList(), null, false, emptyList(), content = content)

    /** Записи [file] с другого телефона к здешним [local]; та же книга узнается по content. Чужой uri не берется: здесь он
     * не открывается, а номер документа в нем может совпасть с номером другой здешней книги. Место перенесет плеер, узнав
     * по content файл, который выберет человек. */
    fun merge(local: List<BookEntry>, file: List<BookEntry>): List<BookEntry> {
        val there = LinkedHashMap<String, BookEntry>()
        for (f in file) if (f.content.isNotEmpty()) there[f.content] = there[f.content]?.let { merge(it, f) } ?: f.copy(uri = LOST + f.content, playing = false)
        val here = local.mapTo(HashSet()) { it.content }
        return local.map { e -> there[e.content]?.let { merge(e, it) } ?: e } + there.values.filter { it.content !in here }
    }
    /** Вместо uri у книги с другого телефона, пока ее файл не выбрали здесь. */
    const val LOST = "content://lost/"

    /** Одна книга с двух телефонов: место со всем, что к нему относится, - где читали позже, здешнее тогда остается в недавних;
     * недавние места, закладки и правки обоих, на одном и том же месте здешняя. */
    private fun merge(here: BookEntry, there: BookEntry): BookEntry {
        val later = readAt(there) > readAt(here)
        val place = if (!later) here else there.copy(uri = here.uri, title = here.title, author = here.author, playing = false, openedAt = maxOf(here.openedAt, there.openedAt),
            length = if (there.length > 0) there.length else here.length, tempo = if (there.tempo > 0) there.tempo else here.tempo)
        val marks = (here.bookmarks + there.bookmarks).distinctBy { it.offset }
        // слова пустые: список возьмет их из книги
        val left = Place(here.position, readAt(here), "").takeIf { later && here.position > 0 && here.position != there.position }
        return place.copy(bookmarks = if (marks.size > here.bookmarks.size) marks.sortedBy { it.at } else here.bookmarks,
            places = places(here.places, there.places + listOfNotNull(left)),
            edits = (here.edits + there.edits).distinctBy { Triple(it.paraStart, it.from, it.to) })
    }

    /** Когда книгу последний раз читали: открыть могли в понедельник, а слушать до среды (pausedAt растет все чтение). */
    private fun readAt(e: BookEntry) = maxOf(e.openedAt, e.pausedAt)

    /** Последние [PLACES] из обоих списков, на одном месте более поздняя. Повторное слияние ничего не меняет. */
    private fun places(here: List<Place>, there: List<Place>): List<Place> {
        val new = there.filter { t -> here.none { it.offset == t.offset && it.at >= t.at } }
        return if (new.isEmpty()) here else (here + new).sortedByDescending { it.at }.distinctBy { it.offset }.take(PLACES).sortedBy { it.at }
    }
}

/** Главы, как их видит человек: переходы, "до конца главы", номер, пауза перед главой. Продолжение длинной
 * главы (Chapter.part) и глава без текста - не главы. */
object Chapters {
    private fun real(doc: BookDoc) = doc.chapters.indices.filter { i -> doc.chapters[i].let { it.paras.isNotEmpty() && !it.part } }
    /** Номер главы в doc.chapters, в которой [offset]. */
    fun at(doc: BookDoc, offset: Int): Int = real(doc).run { lastOrNull { doc.chapters[it].start <= offset } ?: firstOrNull() ?: 0 }
    /** Начало главы через [step] от той, в которой [offset]; null - такой нет. */
    fun near(doc: BookDoc, offset: Int, step: Int): Int? = real(doc).run { getOrNull(indexOf(at(doc, offset)) + step) }?.let { doc.chapters[it].start }
    fun starts(doc: BookDoc): Set<Int> = real(doc).map { doc.chapters[it].start }.toSet()
}

/** Сколько знаков книги звучит за минуту, для оценки оставшегося времени: по словам, которые прошли подряд, вместе с
 * паузами между ними. До минуты звука - прикидка из темпа. */
class ReadSpeed(tempo: Float) {
    private var chars = 0L
    private var ms = 0L
    private var last = 0
    private var lastAt = -1L
    var tempo = tempo
        set(v) { chars = (chars * v / field).toLong(); field = v }

    fun word(offset: Int, now: Long) {
        if (offset == last && lastAt >= 0) return   // вставленная сноска: все ее слова на месте метки, время досчитает слово за ней
        if (lastAt >= 0 && offset > last) { chars += offset - last; ms += now - lastAt }
        last = offset; lastAt = now
        if (ms > 600_000) { ms /= 2; chars /= 2 }   // новое важнее старого
    }
    /** Дальше не подряд: пауза, переход, пропуск. */
    fun jump() { lastAt = -1 }

    val perMin: Int get() = (if (ms < 60_000) (GUESS * tempo).toInt() else (chars * 60_000 / ms).toInt()).coerceAtLeast(1)
    private companion object { const val GUESS = 800 }
}

/** Вывод встал: голова трека не движется дольше [limitMs]. Отсчет от первого вопроса, пока движется - заново. */
class Stall(private val limitMs: Long) {
    private var head = -1L
    private var at = 0L
    fun stuck(head: Long, now: Long): Boolean {
        if (head != this.head) { this.head = head; at = now }
        return now - at > limitMs
    }
}
