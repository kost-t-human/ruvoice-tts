package ru.kost.ruvoice.player

import android.media.AudioManager
import android.view.KeyEvent
import ru.kost.ruvoice.SileroTtsService
import ru.kost.ruvoice.audio.Pcm
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookParser
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.library.LibBook
import ru.kost.ruvoice.library.LibBy
import ru.kost.ruvoice.library.LibRules
import ru.kost.ruvoice.reader.BookRules
import ru.kost.ruvoice.reader.ReaderRules
import kotlin.math.abs

/** Решения плеера без Android: сколько отмотать, можно ли запустить чтение кнопкой, что делать с фокусом. */
object PlayerRules {
    /** Темп звука: ползунок плеера поверх ползунка RuVoice, вместе не дальше предела движка. */
    fun pace(tempo: Float, engine: Float): Float = (tempo * engine).coerceIn(0.5f, MAX_TEMPO)

    /** Во сколько раз усилить готовый звук (меньше 1 - тише): громкость книги поверх громкости RuVoice, с которой он посчитан, вместе не выше [Pcm.MAX_GAIN]. */
    fun gain(book: Float, engine: Float): Float = minOf(book, (Pcm.MAX_GAIN / engine).coerceAtLeast(1f))

    private const val MIN = 60_000L

    /** Сколько прошло с [pausedAt] (0 - паузы не было), по обычным часам: время переживает смерть процесса. */
    fun pausedFor(pausedAt: Long, now: Long): Long = if (pausedAt == 0L) 0 else (now - pausedAt).coerceAtLeast(0)

    /** [PlayerPrefs.pauseBack]: чем дольше пауза, тем больше; то же, но вдвое дальше. */
    const val BACK_AUTO = -1
    const val BACK_MORE = -2

    /** На сколько предложений отмотать при продолжении после паузы; [how] - [BACK_AUTO], [BACK_MORE] или всегда столько. */
    fun rewind(pausedMs: Long, how: Int = BACK_AUTO): Int = when {
        how >= 0 -> how
        how == BACK_MORE -> listOf(1, 2, 4, 6)[rewind(pausedMs)]
        pausedMs < MIN -> 0
        pausedMs < 10 * MIN -> 1
        pausedMs < 60 * MIN -> 2
        else -> 3
    }

    /** Машина и колонка жмут play сами, едва подключившись: после паузы дольше 30 минут play в первые 10 с после
     * подключения не от человека. Работает, пока сервис жив: поднятый самой кнопкой подключения не видел и играет. [connectedMs]: сколько прошло с подключения аудиоустройства, null - неизвестно.
     * [pressedMs]: сколько с прошлого нажатия, если второе после подключения считать человеком; раньше полутора секунд это машина
     * повторяет свое. null - не считать. */
    fun buttonMayStart(pausedMs: Long, connectedMs: Long?, guardMs: Long = 10_000, pressedMs: Long? = null): Boolean =
        pausedMs <= 30 * MIN || connectedMs == null || connectedMs > guardMs || pressedMs != null && pressedMs in 1500..connectedMs

    /** Громкость сменил человек клавишей: на одно деление. Программа и подключенные наушники ставят сразу нужную, и сразу после
     * подключения не в счет и одно деление. У края шкалы клавиша ничего не меняет, и такого нажатия не видно. [connectedMs] - как у [buttonMayStart]. */
    fun volumeKey(was: Int, now: Int, connectedMs: Long?): Boolean = abs(now - was) == 1 && (connectedMs == null || connectedMs > 10_000)

    /** Кнопка гарнитуры не включает книгу поверх чужой читалки: система отдает кнопку сессии того uid, чей звук начался
     * последним, а речь движка идет от нашего. Между кусками читалки бывают паузы, отсюда 3 с. [spokeAt] - SileroTtsService.otherSpokeAt. */
    fun buttonOverSpeech(spokeAt: Long, now: Long): Boolean = now - spokeAt < 3_000

    enum class Focus { NONE, DUCK, UNDUCK, PAUSE, RESUME, STOP, TIMER_STOP }

    /** [firing]: таймер сработал, дочитывается предложение; [focusPaused]: пауза от прошлой потери фокуса; [duckPauses]: на
     * подсказках навигатора не тише, а пауза, как на звонке; [resumes]: после звонка продолжать самой. После подсказок - всегда. */
    fun onFocus(change: Int, playing: Boolean, firing: Boolean, focusPaused: Boolean, duckPauses: Boolean = false, resumes: Boolean = true): Focus = when (change) {
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK ->
            if (duckPauses) onFocus(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, playing, firing, focusPaused) else Focus.DUCK
        AudioManager.AUDIOFOCUS_GAIN -> if (focusPaused) Focus.RESUME else Focus.UNDUCK
        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT, AudioManager.AUDIOFOCUS_LOSS -> when {
            firing -> Focus.TIMER_STOP
            change == AudioManager.AUDIOFOCUS_LOSS && (playing || focusPaused) -> Focus.STOP
            // и та, что уже молчит на подсказке: зазвонил телефон - ждет человека и она
            playing || focusPaused && !resumes -> if (resumes) Focus.PAUSE else Focus.STOP
            else -> Focus.NONE
        }
        else -> Focus.NONE
    }

    /** Телефон звонит или идет разговор, обычный или в мессенджере: по AudioManager.getMode, разрешения на это не нужно. */
    fun inCall(mode: Int): Boolean = mode in AudioManager.MODE_RINGTONE..AudioManager.MODE_IN_COMMUNICATION

    /** За сколько секунд до остановки таймер предупреждает и сколько минут добавляет к нему "+": из чего выбирают в настройках. */
    /** Сила отзвука комнаты, процентов: -18, -13 и -9 дБ к голосу, и мягкость, дБ. Выбраны на слух, 29.12.2026. */
    val ROOMS = listOf(0, 13, 22, 35)
    val SOFTS = listOf(0, 4, 8)
    val WARN_SECS = listOf(15, 30, 60, 120, 300)
    val MORE_MINS = listOf(5, 10, 15, 20, 30)

    /** Громкость в последние [windowMs] таймера: от 1.0 к 0.1. */
    fun fade(leftMs: Long, windowMs: Long = MIN): Float = (0.1f + 0.9f * leftMs / windowMs).coerceIn(0.1f, 1f)

    /** Нажали паузу на наушниках, пока книга затихает: человек не спит, и таймер заводится заново вместо паузы. [warning] -
     * [PlayerPrefs.timerWarning], [warned] - последняя минута уже идет. */
    fun pressExtends(on: Boolean, playing: Boolean, warning: Int, warned: Boolean): Boolean = on && playing && warning == 2 && warned

    /** Касание страницы заводит таймер заново: [set] - [PlayerPrefs.timerTouch], [ending] - таймер уже предупредил или вышел. */
    fun touchExtends(set: Int, ending: Boolean): Boolean = set == 0 || set == 1 && ending

    /** Таймер предупреждает о конце, а до конца главы [leftMs]: дочитать ее, если это не дольше [maxMin] минут; 0 - не дочитывать. */
    fun finishChapter(leftMs: Long, maxMin: Int): Boolean = leftMs in 1..maxMin * MIN

    /** Встряхивание продолжает чтение только [waitMs] после остановки по таймеру. [timerStoppedAt] (elapsedRealtime) null:
     * чтение встало не от таймера (пауза, фокус, наушники, конец книги) или ожидание отменила команда. */
    fun shakeResumes(timerStoppedAt: Long?, now: Long, waitMs: Long): Boolean = timerStoppedAt != null && now - timerStoppedAt in 0..waitMs
    /** Сколько секунд его ждать: из чего выбирают в настройках. */
    val SHAKE_SECS = listOf(30, 60, 120, 300)
    /** Столько после остановки человек точно не спит: "играть" ведет к месту остановки. */
    const val JUST_MS = MIN

    /** Час [hour] ночной: с [from] до [to], можно через полночь; одинаковые - весь день. */
    fun nightHour(hour: Int, from: Int, to: Int): Boolean = if (from < to) hour in from until to else hour >= from || hour < to

    /** Место на [minutes] минут слушателя раньше [offset]; [perMin] - [ReadSpeed.perMin]. */
    fun minutesBack(offset: Int, minutes: Int, perMin: Int): Int = (offset - minutes * perMin).coerceAtLeast(0)

    /** Обычные сроки таймера сна, минуты. */
    val TIMER_TERMS = listOf(10, 15, 20, 30, 45, 60, 90, 120)
    private val TERM_GAP = Regex("[,;\\s，；、]+")

    /** Список сроков, который набрал человек или прислал файл настроек: 1-1440 минут, до 12 разных, по возрастанию; null - не годится. */
    fun timerTerms(text: String): List<Int>? {
        val all = text.split(TERM_GAP).filter { it.isNotEmpty() }.map { t -> t.toIntOrNull()?.takeIf { it in 1..24 * 60 } ?: return null }
        return all.distinct().sorted().takeIf { it.size in 1..12 }
    }

    /** Самый быстрый темп книги, как у ползунка RuVoice. Старый телефон так не успевает (A32 - до x3), новый успевает. */
    const val MAX_TEMPO = SileroTtsService.SR_MAX_RATE
    /** Обычные темпы на кнопках листа и настроек и шаги, которыми лист меняет темп. */
    val TEMPOS = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
    val TEMPO_STEPS = listOf(0.05f, 0.1f, 0.25f)
    private val TEMPO_GAP = Regex("[;\\s，；、]+")

    /** Список темпов, который набрал человек или прислал файл настроек: 0.5-6 с точностью ползунка, до 8 разных, по возрастанию; null - не
     * годится. Запятая внутри числа дробная, если точек в нем нет: "0,75 1,5" и "0.75,1.5". */
    fun tempos(text: String): List<Float>? {
        val all = text.split(TEMPO_GAP).flatMap { t -> t.trim(',').let { if ('.' in it) it.split(',') else listOf(it.replace(',', '.')) } }.filter { it.isNotEmpty() }
            .map { t -> t.toFloatOrNull()?.takeIf { it in 0.5f..MAX_TEMPO }?.let(ReaderRules::snapTempo) ?: return null }
        return all.distinct().sorted().takeIf { it.size in 1..8 }
    }

    /** До конца скольких глав заводится таймер, самое большее. */
    const val MAX_CHAPTERS = 5
    /** Срок таймера "до закладки": на один раз, привычным сроком не становится. */
    const val TO_MARK = -100
    /** Предложение ближайшей закладки за [at]: перед ним встанет таймер; null - впереди закладок нет. [start] - начало предложения по
     * месту: границы предложений могли сменить после того, как закладку поставили. */
    fun nextMark(marks: List<Int>, at: Int, start: (Int) -> Int): Int? = marks.filter { it > at }.sorted().asSequence().map(start).firstOrNull { it > at }

    /** Выбранный срок, а если его в списке [terms] нет - ближайший, из двух одинаково близких меньший. Выключенный (0) и главы (меньше нуля) не меняются. */
    fun nearestTerm(minutes: Int, terms: List<Int>): Int = if (minutes <= 0) minutes else terms.minBy { abs(it - minutes) }

    /** Начало последнего IMAGE-абзаца не позже [offset]; [starts] по возрастанию. */
    fun lastImage(starts: IntArray, offset: Int): Int? = starts.lastOrNull { it <= offset }

    /** Во сколько раз пауза после абзаца длиннее обычной; [breaks] - [PlayerPrefs.breakPauses]. */
    fun pauseFactor(kind: ParaKind, beforeChapter: Boolean, breaks: Int = 1): Int = when {
        beforeChapter -> 4
        kind == ParaKind.SCENE -> 3
        kind == ParaKind.TITLE || kind == ParaKind.SUBTITLE -> 2
        else -> 1
    }.let { if (it == 1) 1 else (it * breaks).coerceAtLeast(1) }

    /** Тишина перед первым звуком, мс; -1 - сама ([leadIn]). */
    val LEAD_INS = listOf(-1, 0, 300, 600, 1000, 1500)
    /** Сколько ее: выход просыпается, и подъем громкости съел бы начало слова; [bluetooth] просыпается дольше. */
    fun leadIn(set: Int, bluetooth: Boolean): Int = if (set >= 0) set else if (bluetooth) 600 else SileroTtsService.LEAD_IN_MS
    /** Числа пробы на слух: короткие, и без начала ни одно не становится другим (потому без восьми: оно стало бы семью). */
    val LEAD_NUMBERS = listOf(2, 3, 5, 6, 7, 9, 10, 20, 30, 40)
    /** Самый короткий срок пробы, при котором число прозвучало целиком ([whole]: срок - целиком ли). Если срок длиннее его съел,
     * короткому просто повезло. null - такого нет. */
    fun leadPick(whole: Map<Int, Boolean>): Int? = whole.keys.sortedDescending().takeWhile { whole[it] == true }.lastOrNull()

    /** Сколько секунд стоять на картинке: [set] - [PlayerPrefs.imageStop], 0 - нисколько, -1 - пока не попросят дальше. При погашенном
     * экране смотреть не на что и ждать некого. */
    fun imageStop(set: Int, screenOn: Boolean): Int = if (set < 0 && !screenOn) 10 else set

    /** Пауза после абзаца, 0 - нет: [read] - из него что то прозвучало, [muted] - его кусок молчит по просьбе человека. Весь
     * молчащий абзац своей паузы не дает: между соседями одна обычная. */
    fun pauseAfter(kind: ParaKind, read: Boolean, muted: Boolean, beforeChapter: Boolean, breaks: Int = 1): Int =
        pauseFactor(if (!read && muted) ParaKind.TEXT else kind, beforeChapter, breaks).let { if (read || it > 1) it else 0 }

    /** Тишина после абзаца, мс: [ms] в [factor] раз. Длинную главы и сцены дальше не растят: 20 с вышли бы парой минут. После
     * [last] ждать нечего. */
    fun pauseMs(ms: Int, factor: Int, last: Boolean): Int =
        if (last) minOf(ms, PlayerPrefs.MAX_PAUSE) * factor else minOf(ms * factor, maxOf(ms, PlayerPrefs.MAX_PAUSE * 8))

    /** Ползунок длинной паузы: до [PlayerPrefs.MAX_PAUSE] деление - 50 мс, дальше секунда. */
    const val PAUSE_FINE = PlayerPrefs.MAX_PAUSE / 50
    const val PAUSE_STEPS = PAUSE_FINE + (PlayerPrefs.LONG_PAUSE - PlayerPrefs.MAX_PAUSE) / 1000
    fun pauseAt(step: Int): Int = if (step <= PAUSE_FINE) step * 50 else PlayerPrefs.MAX_PAUSE + (step - PAUSE_FINE) * 1000
    fun pauseStep(ms: Int): Int = if (ms <= PlayerPrefs.MAX_PAUSE) (ms + 25) / 50 else PAUSE_FINE + (ms - PlayerPrefs.MAX_PAUSE + 500) / 1000

    /** Недавние места вместе с [p]: не чаще одного в минуту, кроме [always], последние [PLACES]. */
    fun addPlace(places: List<Place>, p: Place, always: Boolean = false): List<Place> =
        if (!always && places.lastOrNull()?.let { p.at - it.at in 0 until MIN } == true) places else (places + p).takeLast(PLACES)
    const val PLACES = 10
    /** Таймер завели на месте [p]. По прежнему уснули - утром могут искать и его: оно остается в недавних, хоть бы чтение уже и продолжили. */
    fun timed(e: BookEntry, p: Place): BookEntry = e.copy(timerAt = p,
        places = e.timerAt?.takeIf { (e.stoppedByTimer || e.slept != null) && it.offset != p.offset }?.let { old -> (e.places + old).sortedBy { it.at }.takeLast(PLACES) } ?: e.places)

    /** Первые слова [text] с [from], целиком и не длиннее [max]. */
    fun words(text: String, from: Int, max: Int = 60): String {
        val t = text.substring(from.coerceIn(0, text.length)).trim()
        return if (t.length <= max) t else t.take(max + 1).substringBeforeLast(' ', t.take(max)).trim()
    }

    /** Ближайшее к [offset] место книги [doc], слов которого хватит ее узнать ([anchors]): сперва вперед, потом назад. На странице
     * глазами слов нет вовсе, а начало чтения бывает и "Глава 5". null - в книге одни короткие строки. */
    fun anchor(doc: BookDoc, offset: Int, now: Long): Place? {
        val (c, n) = doc.paraAt(offset); val near = doc.chapters[c].paras
        fun place(from: Int, p: Para) = words(p.text, from).takeIf(::telling)?.let { Place(p.start + p.text.indexOf(it, from), now, it) }
        return place((offset - near[n].start).coerceAtLeast(0), near[n])
            ?: (near.asSequence().drop(n + 1) + doc.chapters.asSequence().drop(c + 1).flatMap { it.paras }).firstNotNullOfOrNull { place(0, it) }
            ?: (near.take(n + 1).asReversed().asSequence() + doc.chapters.take(c).asReversed().asSequence().flatMap { it.paras.asReversed() }).firstNotNullOfOrNull { place(0, it) }
    }

    /** Чем кончилось открытие книги: список, ее запись (playing в ней - как было до открытия, в списке уже false), чьи прежние
     * uri теперь ни при чем, и новая ли это версия файла с перенесенным местом. [moved] - запись прежней версии: под прежним content ее
     * в списке больше нет. */
    class Opening(val all: List<BookEntry>, val entry: BookEntry, val gone: List<String>, val updated: Boolean, val moved: BookEntry?)

    /** Открыли файл [uri] с содержимым [content] (хеш) и разобрали в [doc]; [file] - имя файла, [untitled] - название безымянной.
     * Книга узнается по содержимому, под каким бы uri ни лежала. Незнакомое содержимое по знакомому uri - новая версия той же
     * книги, если название и автор прежние, а у файла без своего названия - если в тексте нашлись слова хоть одного места
     * (главу дописали в "1.txt"); иначе другая книга, а прежняя ждет своего файла ([shelve]). Новую версию мог раньше открыть
     * другой телефон: тогда запись о ней уже есть, и прежняя с ней сливается.
     * Обрезок ([shortCopy]) сюда не доходит. */
    fun open(all: List<BookEntry>, uri: String, file: String, doc: BookDoc, untitled: String, content: String, now: Long): Opening {
        val known = known(all, uri, content, now)
        val here = all.firstOrNull { it.uri == uri && it.content != content }
        val same = here != null && sameBook(here, doc, file)
        val title = doc.title.ifBlank { untitled }
        val moved = if (same) rebase(here!!, doc, other = true) else null
        val old = if (moved == null) known else if (known == null) moved
            // как с общей папкой: снятая там закладка не возвращается
            else merge(moved, rebase(known, doc), now, Auto(emptyMap(), null)).copy(signs = moved.signs.or(known.signs), queue = known.queue, order = known.order)
        val e = (if (old == null) rebase(BookEntry(uri, title, doc.author, 0, now, emptyList(), null, false, emptyList(), content = content), doc)
            else rebase(old, doc).copy(uri = uri, title = title, author = doc.author, openedAt = now, content = content, readAt = readAt(old)))
            .let { if (here == null || here.queue.isEmpty()) it else it.copy(queue = here.queue, order = here.order, voice = it.voice.ifEmpty { here.voice }) }.copy(length = doc.length)   // файл пачки заменили - он в ней остался
        val rest = all.filter { it.uri != uri && it.content != content } + e.copy(playing = false)
        return Opening(if (here == null || same) rest else shelve(rest, here, now), e,
            all.filter { it.content == content && it.uri != uri }.map { it.uri }, same && !blank(here!!), here.takeIf { same })
    }
    /** Файл [doc] - та же книга, что [e]. */
    private fun sameBook(e: BookEntry, doc: BookDoc, file: String): Boolean {
        return if (named(doc, file)) sameName(e.title, e.author, doc) else anchors(e, doc).keys.any { telling(it.words) }
    }
    /** Название из имени файла о книге не говорит: "1.txt" бывает у любой. */
    fun named(doc: BookDoc, file: String) = doc.title.isNotBlank() && (doc.author.isNotBlank() || plain(doc.title) != plain(stem(file.substringAfterLast('/'))))
    fun sameName(title: String, author: String, doc: BookDoc) = plain(title) == plain(doc.title) && plain(author) == plain(doc.author)
    /** Поверх книги [uri] скопировали ее же файл, но не весь ([BookDoc.torn]), и место или закладки остались за его концом: обрезок не
     * открывать, запись с ними ждет целого файла, прежнего или нового. */
    fun shortCopy(all: List<BookEntry>, uri: String, file: String, doc: BookDoc, content: String) = doc.torn && all.any { e ->
        e.uri == uri && e.content != content && far(e) >= doc.length && (e.length <= 0 || doc.length < maxOf(e.length, far(e))) && sameBook(e, doc, file) }
    /** Самое дальнее, что в книге отмечено. */
    private fun far(e: BookEntry) = maxOf(e.position, e.view, (e.places + e.bookmarks).maxOfOrNull { it.offset } ?: 0)
    /** Столько букв подряд в чужой книге не совпадут: "Глава первая" есть у многих. */
    private const val OWN_WORDS = 20
    private fun telling(words: String) = words.count { it.isLetter() } >= OWN_WORDS
    private fun plain(s: String) = s.lowercase().replace('ё', 'е').filterNot { it.isWhitespace() }
    /** Записи о книге с содержимым [content] одной; первой - та, что под [uri]. */
    private fun known(all: List<BookEntry>, uri: String, content: String, now: Long): BookEntry? =
        all.filter { it.content == content }.sortedByDescending { it.uri == uri }.reduceOrNull { a, b -> merge(a, b, now) }
    private fun blank(e: BookEntry) = e.position <= 0 && e.view <= 0 && e.finishedAt == 0L && e.places.isEmpty() && e.bookmarks.isEmpty() && e.edits.isEmpty() && e.note.isEmpty()

    /** Файла книги [e] по ее uri больше нет, там другая: запись ждет его под [LOST], как книга с другого телефона, но в последних
     * не видна (openedAt 0). Пустую хранить незачем; из ждущих без закладок и правок остаются [MAX_SHELVED] последних. */
    private fun shelve(rest: List<BookEntry>, e: BookEntry, now: Long): List<BookEntry> {
        if (blank(e) || e.content.isEmpty()) return rest
        val a = e.copy(uri = LOST + e.content, openedAt = 0, readAt = readAt(e), playing = false, queue = "", order = 0, timer = 0)
        rest.firstOrNull { it.content == a.content }?.let { return rest - it + merge(it, a, now) }
        val waiting = (rest + a).filter { it.uri.startsWith(LOST) && it.openedAt == 0L }
        val extra = waiting.filter { it.bookmarks.isEmpty() && it.edits.isEmpty() }.sortedBy(::readAt).take((waiting.size - MAX_SHELVED).coerceAtLeast(0))
        return rest + a - extra.toSet()
    }
    private const val MAX_SHELVED = 100

    /** Поменять запись книги, открытой как [open]. По ее uri в списке уже может быть другая книга, поэтому сверяется и содержимое.
     * Записи нет (диск был полон, когда книгу открывали) - заводится, а uri занят - среди ждущих файла. */
    fun change(all: List<BookEntry>, open: BookEntry, change: (BookEntry) -> BookEntry): List<BookEntry> {
        val old = all.filter { it.content == open.content }.let { l -> l.firstOrNull { it.uri == open.uri } ?: l.firstOrNull() }
        val new = change(old ?: open)
        return when {
            new === old -> all
            old != null -> all.map { if (it === old) new else it }
            all.none { it.uri == open.uri } -> all + new
            else -> shelve(all, new, 0)
        }
    }

    /** Запись с закладкой [p], на том же месте прежняя заменяется, а ее заметка остается; null - закладок уже [MAX_MARKS]. */
    fun marked(e: BookEntry, p: Place): BookEntry? {
        val (old, other) = e.bookmarks.partition { it.offset == p.offset }
        val q = p.copy(at = maxOf(p.at, back(e, p)))
        return if (other.size < MAX_MARKS) e.copy(bookmarks = other + q.noted(old.maxByOrNull { it.noteAt })) else null
    }
    /** Не раньше этого закладку [p] ставят заново: позже, чем сняли, чьи бы часы ни спешили. */
    private fun back(e: BookEntry, p: Place) = e.removed.filter { same(it, p) }.maxOfOrNull { it.at + 1 } ?: 0
    private fun Place.noted(by: Place?) = if (by == null) this else copy(note = by.note, noteAt = by.noteAt)
    /** Заметка [text] к закладке [p], пустая ее убирает; менять нечего - та же запись. Пока писали, закладку мог снять другой телефон:
     * с заметкой она возвращается. */
    fun noted(e: BookEntry, p: Place, text: String, now: Long): BookEntry {
        val note = text.trim().take(Place.MAX_NOTE); val mine = e.bookmarks.filter { same(it, p) }
        return when {
            mine.isEmpty() -> if (note.isEmpty()) e else e.copy(bookmarks = e.bookmarks + p.copy(note = note, noteAt = maxOf(now, back(e, p))))
            mine.all { it.note == note } -> e
            else -> e.copy(bookmarks = e.bookmarks.map { if (it in mine) it.copy(note = note, noteAt = maxOf(now, it.noteAt + 1)) else it })
        }
    }
    /** Закладок в книге: при постановке, слиянии и в файле для другого телефона. */
    const val MAX_MARKS = 1000

    /** Книгу читали глазами, на экране страница с места [offset], рядом приметное место [anchor]. Страница та же, что и была, -
     * книгу только открыли, но у записи старой версии приметы еще нет. */
    fun viewed(e: BookEntry, offset: Int, now: Long, anchor: Place? = null): BookEntry =
        if (e.view != offset) e.copy(view = offset, readAt = maxOf(now, e.readAt + 1), anchor = anchor ?: e.anchor) else if (e.anchor == null && anchor != null) e.copy(anchor = anchor) else e

    /** Список после отметки "дочитана" у файла [uri]. Записи нет - книга с тем же содержимым, загруженная с другого телефона или
     * открытая другим путем, переезжает сюда со всем, что в ней есть, а если нет и такой - добавляется [fresh] (null - нечего).
     * [open]: эту книгу держит плеер, и пишет он по ее uri - ее запись остается на месте. */
    fun marked(all: List<BookEntry>, uri: String, fresh: BookEntry?, now: Long, open: String?): List<BookEntry> {
        val old = all.firstOrNull { it.uri == uri } ?: all.firstOrNull { it.content.isNotEmpty() && it.content == fresh?.content && it.uri != open }
        val e = old ?: fresh ?: return all
        return all.filter { it !== old } + e.copy(uri = uri, finishedAt = finished(e, now))
    }

    /** Время отметки "дочитана": позже чтения и снятия прежней, даже если те - с телефона, чьи часы спешат. */
    fun finished(e: BookEntry, now: Long) = maxOf(now, e.unfinishedAt + 1, e.readAt)

    /** Кто читает книгу: [own] - ее свой голос, за ним [books] - голос книг из настроек плеера; null - общий голос приложения.
     * Голос, которого больше нет (удалили пак), уступает следующему. */
    fun voice(own: String, books: String, known: (String) -> Boolean): String? =
        listOf(own, books).firstOrNull { it.isNotEmpty() && known(it) }

    /** Книге [uri] - свой голос, "" - снять. Пачка файлов - одна книга, и голос у нее один. */
    fun voiced(all: List<BookEntry>, uri: String, voice: String): List<BookEntry> {
        val queue = all.firstOrNull { it.uri == uri }?.queue.orEmpty()
        fun mine(e: BookEntry) = (e.uri == uri || queue.isNotEmpty() && e.queue == queue) && e.voice != voice
        return if (all.none(::mine)) all else all.map { if (mine(it)) it.copy(voice = voice) else it }
    }

    /** Когда книгу начали сначала: позже прежнего места и не раньше отметки "дочитана", чьи бы часы ни спешили, иначе их вернул бы другой телефон. */
    fun again(e: BookEntry, now: Long) = maxOf(now, e.readAt + 1, e.finishedAt)
    /** "Начать сначала": места и сна будто не было, отметка "дочитана" снята, прежнее место ждет в недавних (слова список возьмет из
     * книги). */
    fun restart(e: BookEntry, now: Long): BookEntry = e.copy(position = 0, view = -1, pausedAt = now, readAt = again(e, now), finishedAt = 0, marks = emptyList(), slept = null,
        stoppedByTimer = false, timer = 0, sessionStart = null, timerAt = null, places = if (e.position > 0) addPlace(e.places, Place(e.position, now, ""), always = true) else e.places)

    // --- несколько файлов подряд ---

    /** Больше за раз не берется: постоянных прав на файлы у приложения немного, и старые система отбирает молча. */
    const val MAX_QUEUE = 100

    /** Файл пачки: [name] - как его показывает телефон. */
    data class Picked(val uri: String, val name: String, val content: String)

    private val EXT = Regex("(?:\\.[a-z]\\w{0,7}(?=\\.(?:zip|gz)$))?\\.[a-z]\\w{0,7}$", RegexOption.IGNORE_CASE)
    private val PIECE = Regex("\\d+|\\D+")
    /** Имя файла без ".txt" и ".fb2.zip". */
    fun stem(name: String): String = name.replace(EXT, "").ifBlank { name }

    /** Имена файлов по порядку глав: числа по величине, регистр и "ё" не важны. */
    val naturalOrder: Comparator<String> = Comparator { a, b ->
        fun names(x: String, y: String) = compare(pieces(x), pieces(y))
        // без расширений поровну - по полным именам: у "Книга.Part2" расширением сочтено "Part2"
        names(stem(a), stem(b)).takeIf { it != 0 } ?: names(a, b).takeIf { it != 0 } ?: a.compareTo(b)
    }
    /** Имя для [compare]: на тысячи имен разобрать каждое один раз. */
    fun pieces(s: String): List<String> = PIECE.findAll(s.lowercase().replace('ё', 'е')).map { it.value }.toList()
    fun compare(p: List<String>, q: List<String>): Int {
        fun part(x: String, y: String): Int = if (!x[0].isDigit() || !y[0].isDigit()) x.compareTo(y) else {
            val m = x.trimStart('0'); val n = y.trimStart('0')   // не toInt: в имени бывает и штрихкод
            if (m.length != n.length) m.length - n.length else m.compareTo(n)
        }
        for (i in 0 until minOf(p.size, q.size)) part(p[i], q[i]).let { if (it != 0) return it }
        return p.size - q.size
    }

    /** Список книг, когда выбрали файлы [files] (уже по порядку): одна пачка, первый файл сверху. Книга, которая в списке
     * есть под этим или другим uri, узнается по content и остается со своим местом. Незнакомое содержимое по знакомому uri - новая
     * версия или другая книга, скажет [open]: файлы здесь не разбираются, и запись до тех пор прежняя. Свой голос первой из
     * таких книг получает вся пачка: иначе он сменился бы посреди чтения. */
    fun addQueue(all: List<BookEntry>, files: List<Picked>, now: Long): List<BookEntry> {
        val picked = files.distinctBy { it.content }
        val old = picked.map { f -> known(all, f.uri, f.content, now)
            // дочитанную пачка пропустила бы, не открыв
            ?: all.firstOrNull { it.uri == f.uri }?.let { if (BookRules.finished(it)) it.copy(finishedAt = 0, length = 0) else it } }
        val voice = old.firstNotNullOfOrNull { it?.voice?.ifEmpty { null } }.orEmpty()
        val new = picked.mapIndexed { i, f ->
            (old[i]?.let { it.copy(uri = f.uri, readAt = readAt(it)) } ?: BookEntry(f.uri, stem(f.name), "", 0, 0, emptyList(), null, false, emptyList(), content = f.content))
                .copy(openedAt = now - i, playing = false, queue = "$now", order = i, voice = voice)
        }
        val uris = new.mapTo(HashSet()) { it.uri }; val contents = new.mapTo(HashSet()) { it.content }
        // на место одной книги легла копия другой
        return all.filter { it.uri in uris && it.content !in contents }.fold(all.filter { it.uri !in uris && it.content !in contents } + new) { l, e -> shelve(l, e, now) }
    }

    /** Какой по счету файл пачки [uri] и сколько непрочитанных после него; null - книга сама по себе. */
    class Part(val n: Int, val of: Int, val ahead: Int)
    fun part(all: List<BookEntry>, uri: String): Part? {
        val e = all.firstOrNull { it.uri == uri && it.queue.isNotEmpty() } ?: return null
        val pack = all.filter { it.queue == e.queue }
        return if (pack.size < 2) null else Part(pack.count { it.order <= e.order }, pack.size, pack.count { it.order > e.order && !BookRules.finished(it) })
    }

    /** Начало абзаца впереди или, [back], позади предложения, которое начинается в [from]: из середины абзаца назад - его начало.
     * Картинки и "* * *" не абзацы. null - дальше их нет. */
    fun para(doc: BookDoc, from: Int, back: Boolean): Int? = doc.chapters.asSequence().flatMap { it.paras }.filter { !it.kind.stub && it.text.isNotBlank() }.map { it.start }
        .run { if (back) takeWhile { it < from }.lastOrNull() else firstOrNull { it > from } }

    /** Темп из готовых [all] (по возрастанию) за нынешним [now], за самым быстрым - самый медленный. */
    fun nextTempo(now: Float, all: List<Float>): Float = all.firstOrNull { it > now + 0.001f } ?: all.first()

    /** Что читать после [uri]: первая недочитанная дальше в той же пачке; null - пачка кончилась или ее и не было. */
    fun next(all: List<BookEntry>, uri: String): BookEntry? {
        val e = all.firstOrNull { it.uri == uri && it.queue.isNotEmpty() } ?: return null
        return all.filter { it.queue == e.queue && it.order > e.order && !BookRules.finished(it) }.minByOrNull { it.order }
    }

    /** Книга кончилась: [STOP] - это конец, [OFFER] - конец, но play начнет следующую, [SLEEP] - остановил таймер, [WAIT] - пауза, [GO] -
     * открыть следующую и читать. */
    enum class AtEnd { STOP, OFFER, SLEEP, WAIT, GO }
    /** [file] - дальше есть файл пачки, иначе [series] - есть следующая книга серии. [sleep]: таймер кончился вместе с книгой, и дальше
     * не читают никакую. [go]: играть все еще хотят. [nextFile] и [nextSeries] - как настроено ([PlayerPrefs]). */
    fun atEnd(file: Boolean, series: Boolean, sleep: Boolean, stopped: Boolean, go: Boolean, nextFile: Boolean, nextSeries: Int): AtEnd = when {
        stopped || !file && (!series || sleep) -> AtEnd.STOP
        sleep -> AtEnd.SLEEP
        if (file) !nextFile else nextSeries != SERIES_SELF || !go -> AtEnd.OFFER
        else -> if (go) AtEnd.GO else AtEnd.WAIT
    }
    /** [PlayerPrefs.nextSeries]. */
    const val SERIES_OFFER = 0
    const val SERIES_SELF = 1
    const val SERIES_NEVER = 2

    /** Что предложить после [book]: в той же серии недочитанная с ближайшим большим номером. null - нет ее, у [book] номера нет
     * или этот либо следующий номер стоит у двух книг (две копии, два издания): которая дальше, неясно. */
    fun nextInSeries(book: LibBook, all: List<LibBook>, finished: (LibBook) -> Boolean): LibBook? {
        val at = book.number ?: return null; val series = LibRules.stack(book, LibBy.SERIES).ifEmpty { return null }
        val numbers = all.filter { it.number != null && LibRules.stack(it, LibBy.SERIES) == series }.groupBy { it.number!! }
        if (numbers[at].orEmpty().size > 1) return null
        return numbers.entries.filter { (n, b) -> n > at && !b.all(finished) }.minByOrNull { it.key }?.value?.singleOrNull()
    }

    /** Книги той же серии с меньшим номером, ближайшая первой. */
    fun beforeInSeries(book: LibBook, all: List<LibBook>): List<LibBook> {
        val at = book.number ?: return emptyList(); val series = LibRules.stack(book, LibBy.SERIES).ifEmpty { return emptyList() }
        return all.filter { b -> b.number.let { it != null && it < at } && LibRules.stack(b, LibBy.SERIES) == series }.sortedByDescending { it.number }
    }

    /** Записи [file] с другого телефона к здешним [local]; та же книга узнается по content. Чужой uri не берется: здесь он
     * не открывается, а номер документа в нем может совпасть с номером другой здешней книги. Место перенесет плеер, узнав
     * по content файл, который выберет человек. */
    fun merge(local: List<BookEntry>, file: List<BookEntry>, now: Long = System.currentTimeMillis(), auto: Auto? = null): List<BookEntry> {
        val there = file.filter { it.content.isNotEmpty() }.associate { it.content to it.copy(uri = LOST + it.content, playing = false, timer = 0) }
        val here = local.mapTo(HashSet()) { it.content }
        return local.map { e -> there[e.content]?.let { merge(e, it, now, auto) } ?: e } +
            there.values.filter { e -> e.content !in here && auto?.gone?.get(e.content).let { it == null || touchedAt(e) > it } }
    }
    /** Пороги по самым сильным движениям точной настройки: ворочание [stir], оно же на частоте встряхивания [toss], встряхивание
     * [shake]. (ворочание, встряхивание); null - встряхнули не сильнее, чем ворочались. */
    fun tuned(stir: Float, toss: Float, shake: Float): Pair<Float, Float>? {
        val low = maxOf(stir / 3, NOISE); val high = (toss + shake) / 2
        return if (shake > toss && high > low) low to high else null
    }
    /** Число, которое ввели, от [lo] до [hi]: два знака, как его и показывают, а у [whole] - целое; null - не годится. */
    fun typed(text: String, lo: Float, hi: Float, whole: Boolean = false): Float? = text.trim().replace(',', '.').toFloatOrNull()?.let { Math.round(it * 100) / 100f }?.takeIf { it in lo..hi && (!whole || it % 1 == 0f) }
    const val MAX_FORCE = 20f
    /** Слабее - шум датчика: он есть и у лежащего телефона. */
    const val NOISE = 0.2f

    /** Тот же файл ([content], под любым uri) раньше прочелся целиком, а теперь нет: открыть обрезок - потерять место и закладки за
     * его концом. [cut] - процесс, где разбирался PDF, умер; в кеше обрезка нет, откроют снова - прочтется. Потеряли бы один
     * непрочитанный конец - открываем: PDF, на котором разбор падает всегда, иначе закрыла бы и правка разбора, от которой текст стал короче. */
    fun torn(all: List<BookEntry>, content: String, length: Int, damaged: Boolean, cut: Boolean) = content.isNotEmpty() && (damaged || cut) && all.any { e ->
        e.content == content && length < e.length && (length < e.length * 9L / 10 || cut && far(e) >= length) }

    /** Слияние с общей папкой, без человека и много раз подряд. [gone] - какие книги (content) здесь убрали и когда, [open] - uri книги,
     * открытой в плеере: место у нее держит он. */
    class Auto(val gone: Map<String, Long>, val open: String?)
    /** Когда с книгой [e] последний раз что то делали. Открыли и не читали - не в счет: это время чужих спешащих часов обрезано по
     * здешним ([BookStore.fromJson]) и при каждом чтении файла было бы новым; у старых записей без readAt оно там же и сохранено. */
    fun touchedAt(e: BookEntry) = maxOf(readAt(e), maxOf(e.finishedAt, e.unfinishedAt, e.noteAt), (e.bookmarks + e.removed).maxOfOrNull { it.at } ?: 0)

    /** Снятая закладка помнится полгода: телефон, который за это время ни разу не достал до общей папки, вернет ее. */
    const val GONE_MS = 180 * 24 * 60 * MIN
    fun unmark(e: BookEntry, p: Place, now: Long) = e.copy(bookmarks = e.bookmarks.filterNot { same(it, p) }, removed = e.removed.filter { now - it.at < GONE_MS && !same(it, p) } + Place(p.offset, maxOf(now, p.at, p.noteAt), p.words))
    /** Запись [e], в которой человек сменил правки или "не читать" записи [was]: когда. И когда книгу начали. */
    fun timed(was: BookEntry, e: BookEntry, now: Long): BookEntry = began(was, if (e.edits == was.edits && e.skips == was.skips) e
        else e.copy(editsAt = was.edits().changed(e.edits().set, now).at, skipsAt = was.skips().changed(e.skips().set, now).at), now)
    private fun began(was: BookEntry, e: BookEntry, now: Long) = if (was.readAt == 0L && was.position <= 0 && e.readAt > 0 && e.startedAt == 0L) e.copy(startedAt = now) else e
    /** Правки и "не читать" обеих записей ([Fixes.merge]). [mixed] - смещения в них по разным разборам: из общей папки тогда берется
     * только то, что не привязано к месту. Остальное - когда обе книги откроют в одной версии. */
    private fun fixed(here: BookEntry, there: BookEntry, now: Long, mixed: Boolean, auto: Boolean): BookEntry {
        val theirs = there.edits().let { f -> if (mixed && auto) Fixes(f.set.filterKeys { it.whole }, f.at.filterKeys { it.whole }) else f }
        val e = here.edits().merge(theirs, now, byHand = !auto).let { if (mixed) it else apart(it) }; val s = here.skips().merge(there.skips(), now, byHand = !auto)
        return here.copy(edits = e.set.values.toList(), editsAt = e.at, skips = s.set.values.toList(), skipsAt = s.at)
    }
    /** На двух телефонах поправили слово и фразу с ним: остается поздняя, как если бы правили на одном. */
    private fun apart(f: Fixes<ParaEdit, ParaEdit>): Fixes<ParaEdit, ParaEdit> {
        val lost = HashMap<ParaEdit, Long>()
        for (l in f.set.keys.filter { !it.whole }.groupBy { it.paraStart }.values) for (a in l)
            l.filter { it.from < a.to && a.from < it.to && f.time(it) > f.time(a) }.maxOfOrNull(f::time)?.let { lost[a] = it }
        return if (lost.isEmpty()) f else Fixes(f.set - lost.keys, f.at + lost)
    }
    private fun same(a: Place, b: Place) = a.offset == b.offset && sameWords(a, b)
    private fun sameWords(a: Place, b: Place) = a.words == b.words || a.words.isEmpty() || b.words.isEmpty()
    /** Вместо uri у книги с другого телефона, пока ее файл не выбрали здесь. */
    const val LOST = "content://lost/"

    /** Одна книга с двух телефонов: место со всем, что к нему относится, - где читали позже, другое остается в недавних;
     * недавние места, закладки и правки обоих, одна и та же - здешняя, а с временем - поздняя. Снятое [auto] держит снятым, а загруженное
     * рукой ставит заново. */
    private fun merge(here: BookEntry, there: BookEntry, now: Long, auto: Auto? = null): BookEntry {
        val mixed = here.parser != there.parser
        if (mixed && here.uri == auto?.open) return here   // чужие смещения открытой книге пересчитать некому
        // по другому разбору та же закладка стоит на другом смещении
        fun twin(a: Place, b: Place) = if (auto != null && mixed && a.words.isNotEmpty()) a.words == b.words else same(a, b)
        val removed = here.removed.filter { a -> there.removed.none { twin(it, a) && it.at > a.at } }
            .let { mine -> mine + there.removed.filter { b -> mine.none { twin(it, b) } } }.filter { now - it.at < GONE_MS }
        // заметку написали после того, как закладку сняли на другом телефоне: слова человека важнее
        fun kept(l: List<Place>) = l.mapNotNull { p ->
            val off = removed.filter { twin(it, p) }.maxOfOrNull { it.at } ?: -1
            if (off < maxOf(p.at, p.noteAt)) p else if (auto != null) null else p.copy(at = maxOf(now, off + 1)) }
        // закладка одна и та же - здешняя, а заметка у нее та, что правили позже
        val theirs = kept(there.bookmarks)
        val mine = kept(here.bookmarks).map { p -> p.noted(theirs.filter { twin(p, it) && it.noteAt > p.noteAt }.maxByOrNull { it.noteAt }) }
        val later = readAt(there) > readAt(here)
        val place = if (!later) here else there.copy(uri = here.uri, title = here.title, author = here.author, playing = false, queue = here.queue, order = here.order, openedAt = maxOf(here.openedAt, there.openedAt), readAt = readAt(there),
            length = if (there.length > 0) there.length else here.length, tempo = if (there.tempo > 0) there.tempo else here.tempo, voice = there.voice.ifEmpty { here.voice }, pages = here.pages, pagesFor = here.pagesFor)
        // разные закладки на одном смещении бывают после rebase, поэтому сверяются и слова
        val marks = theirs.filter { t -> mine.none { twin(it, t) } }.distinct().takeLast((MAX_MARKS - mine.size).coerceAtLeast(0))
        val bookmarks = if (marks.isEmpty()) mine else (mine + marks).sortedBy { it.at }
        val places = places(here.places, there.places)
        // сколько звучала: телефоны слушают по очереди и передают счет дальше, поэтому больший, а не сумма
        val word = if (there.noteAt > here.noteAt) there else here
        fun BookEntry.told() = copy(note = word.note, noteAt = word.noteAt, startedAt = listOf(here.startedAt, there.startedAt).filter { it > 0 }.minOrNull() ?: 0, heardMs = maxOf(here.heardMs, there.heardMs))
        val fixes = fixed(here, there, now, mixed, auto != null)
        if (here.uri == auto?.open) return fixes.copy(bookmarks = bookmarks, removed = removed, places = places).told()
        val lost = (if (later) here else there).position
        // отметка "дочитана" с другого телефона гаснет, если здесь после нее читали или где то ее потом сняли
        val unfinished = maxOf(here.unfinishedAt, there.unfinishedAt)
        val ended = (if (place.finishedAt > 0) place.finishedAt else (if (later) here else there).finishedAt.takeIf { it > readAt(place) } ?: 0).takeIf { it > unfinished } ?: 0
        val got = place.copy(finishedAt = ended, unfinishedAt = unfinished, bookmarks = bookmarks, removed = removed,
            // уступившее место остается в списке, даже если десять более поздних его вытеснили: время тогда нынешнее. Слова пустые, список возьмет их из книги.
            // Чужое из общей папки приходит снова и снова, и время у него свое: нынешнее каждый раз вытесняло бы здешнее
            places = if (lost <= 0 || lost == place.position || places.any { it.offset == lost }) places
                else if (auto != null && !later) places(places, listOf(Place(lost, readAt(there), ""))) else (places + Place(lost, now, "")).takeLast(PLACES),
            edits = fixes.edits, editsAt = fixes.editsAt, skips = fixes.skips, skipsAt = fixes.skipsAt, signs = if (auto != null) here.signs else here.signs.or(there.signs),
            offered = here.offered || there.offered, heads = if (auto != null) here.heads else here.heads.ifEmpty { there.heads }).told()
        return if (!mixed || got == here) got else got.copy(parser = 0)   // места по разным разборам: сверить при открытии
    }

    /** Опоры записи в тексте [doc] и где они теперь: места (недавнее, закладка, начало чтения), чьи слова поблизости стоят ровно
     * один раз. Короткая фраза из диалога увела бы не туда. */
    private fun anchors(e: BookEntry, doc: BookDoc): Map<Place, Int> {
        val paras = doc.chapters.flatMap { it.paras }
        // дальше, чем изменилась длина книги, текст не уезжает; запас - на строку, которую разбор переставил
        val room = if (e.length > 0) abs(doc.length - e.length) + 1000 else Int.MAX_VALUE
        // ponytail: каждое место ищется по всей книге: мест десятки, а нужно это, только когда сменился файл или разбор
        return (e.places + e.bookmarks + listOfNotNull(e.sessionStart, e.anchor, e.timerAt)).filter { it.words.isNotEmpty() }.distinct().mapNotNull { p ->
            paras.asSequence().flatMap { q -> generateSequence(q.text.indexOf(p.words)) { q.text.indexOf(p.words, it + 1) }.takeWhile { it >= 0 }.map { q.start + it } }
                .filter { abs(it - p.offset) <= room }.take(2).toList().singleOrNull()?.let { p to it }
        }.toMap()
    }

    /** Запись, сделанная по другой версии разбора: файл тот же, а смещения в нем сдвинулись. Все, что не опора ([anchors]),
     * сдвигается вместе с ближайшей опорой; нет ни одной - остается как было. [other] - сменился и сам файл, это новая версия
     * книги: без опор место остается на той же доле, а отметка "дочитана" гаснет, если книгу дописали. */
    fun rebase(e: BookEntry, doc: BookDoc, other: Boolean = false): BookEntry {
        if (e.parser == BookParser.VERSION && !other) return e
        val found = anchors(e, doc)
        fun known(x: ParaEdit) = if (x.word.isEmpty()) x.copy(word = ParaEdit.UNKNOWN) else x
        val now = e.copy(parser = BookParser.VERSION, edits = e.edits.map(::known), editsAt = e.editsAt.mapKeys { known(it.key) })
            .let { if (other) it.copy(pages = 0, pagesFor = 0) else it }
        if (found.isEmpty() && (!other || e.length <= 0)) return now
        fun shift(o: Int) = found.minByOrNull { abs(it.key.offset - o) }?.let { it.value - it.key.offset } ?: ((o.toLong() * doc.length / e.length).toInt() - o)
        fun by(o: Int) = if (o <= 0) o else (o + shift(o)).coerceIn(0, maxOf(0, doc.length - 1))
        fun at(p: Place) = p.copy(offset = found[p] ?: by(p.offset))
        val starts = doc.chapters.flatMap { it.paras }.associateBy { it.start }
        // правка идет за своим абзацем, если ее слово стоит в нем на том же месте; иначе остается и молчит
        fun edit(x: ParaEdit) = if (x.whole) x else found.entries.sortedBy { abs(it.key.offset - x.paraStart) }.map { x.paraStart + it.value - it.key.offset }.distinct()
            .firstOrNull { s -> starts[s]?.let { x.fits(it.text) } == true }?.let { x.copy(paraStart = it) } ?: x
        val got = now.copy(position = by(e.position), view = by(e.view), marks = e.marks.map { it.copy(offset = by(it.offset)) },
            slept = e.slept?.let { val d = maxOf(shift(it.first), -it.first); it.first + d..it.last + d }, edits = now.edits.map(::edit), editsAt = now.editsAt.mapKeys { edit(it.key) },
            places = e.places.map(::at).asReversed().distinctBy { it.offset }.asReversed(), bookmarks = e.bookmarks.map(::at).distinct(), removed = e.removed.map(::at), sessionStart = e.sessionStart?.let(::at), anchor = e.anchor?.let(::at), timerAt = e.timerAt?.let(::at))
        return if (other && doc.length - e.length > BookRules.TAIL && !BookRules.atEnd(got.copy(length = doc.length))) got.copy(finishedAt = 0) else got
    }

    /** Когда место книги последний раз сменили. В старой записи этого нет: тогда - когда чтение встало, а не слушали - когда
     * открыли. Ее только выбрали и еще не начинали - 0: пустое место не важнее прочитанного на другом телефоне. */
    fun readAt(e: BookEntry): Long = when {
        e.readAt > 0 -> e.readAt
        e.pausedAt > 0 -> e.pausedAt
        e.position == 0 && e.view <= 0 -> 0
        else -> e.openedAt
    }

    /** Последние [PLACES] из обоих списков, на одном месте более поздняя. Повторное слияние ничего не меняет. */
    private fun places(here: List<Place>, there: List<Place>): List<Place> {
        val new = there.filter { t -> here.none { it.offset == t.offset && it.at >= t.at } }
        return if (new.isEmpty()) here else (here + new).sortedByDescending { it.at }.distinctBy { it.offset }.take(PLACES).sortedBy { it.at }
    }
}

/** Что умеют кнопки наушников, а из этого же списка - и кнопки шторки и бока экрана книги; [step] - ход по книге: от удержания повторяется. */
enum class HeadsetAct(val step: Boolean = false) {
    FORWARD(true), BACK(true), PARA_FORWARD(true), PARA_BACK(true), LONG_FORWARD(true), LONG_BACK(true), NEXT_CHAPTER, PREVIOUS_CHAPTER, MARK, TIMER, TEMPO, WHERE, PAUSE, NOTHING;

    /** Тот же шаг в другую сторону; у остального стороны нет. */
    val backward: HeadsetAct get() = when (this) { FORWARD -> BACK; PARA_FORWARD -> PARA_BACK; LONG_FORWARD -> LONG_BACK; NEXT_CHAPTER -> PREVIOUS_CHAPTER; else -> this }

    companion object {
        /** Из чего выбирают две кнопки шторки: шаг по предложениям и пауза там есть и так. */
        val SHADE = listOf(MARK, TIMER, NEXT_CHAPTER, PREVIOUS_CHAPTER, LONG_FORWARD, LONG_BACK, TEMPO, NOTHING)
        /** Из чего выбирают касание и удержание кнопок по бокам от "Читать"; у левой - [backward]. */
        val SIDES = listOf(FORWARD, PARA_FORWARD, LONG_FORWARD, NEXT_CHAPTER)
        /** Записанное [saved], если оно из [among], иначе [usual]. */
        fun of(saved: String, among: List<HeadsetAct>, usual: HeadsetAct) = among.firstOrNull { it.name == saved } ?: usual
    }
}

/** Что стоит в уведомлении с читаемым текстом: от прошлого предложения виден конец, от звучащего - начало, резать по словам. */
object SaidText {
    fun before(text: String, max: Int = 200): String = if (text.length <= max) text else "…" + text.takeLast(max).substringAfter(' ')
    fun now(text: String, max: Int = 400): String = if (text.length <= max) text else text.take(max).substringBeforeLast(' ') + "…"
}

/** Из чего складывается вторая строка шторки, в этом порядке. */
enum class ShadePart {
    SLEEP, PERCENT, LEFT, AUTHOR, CHAPTER, /** Предложение, которое звучит: последним, оно длинное. */ SAY;

    companion object {
        val USUAL = setOf(SLEEP, PERCENT, AUTHOR, CHAPTER)
        /** "" - пустая строка; незнакомое пропускается, а когда знакомого нет вовсе - обычное. */
        fun of(saved: String): Set<ShadePart> = if (saved.isEmpty()) emptySet() else saved.split(',').let { s -> entries.filter { it.name in s } }.toSet().ifEmpty { USUAL }
        fun save(parts: Set<ShadePart>) = entries.filter(parts::contains).joinToString(",")
    }
}

/** Кнопка наушников или машины: что делает без настройки ([act]) и какими кодами приходит. Пуск и пауза не выбираются. */
enum class HeadsetKey(val act: HeadsetAct, vararg val codes: Int) {
    NEXT(HeadsetAct.FORWARD, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD),
    PREVIOUS(HeadsetAct.BACK, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD),
    STOP(HeadsetAct.PAUSE, KeyEvent.KEYCODE_MEDIA_STOP),
    FAST_FORWARD(HeadsetAct.LONG_FORWARD, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD),
    REWIND(HeadsetAct.LONG_BACK, KeyEvent.KEYCODE_MEDIA_REWIND);

    companion object {
        fun of(code: Int): HeadsetKey? = entries.firstOrNull { code in it.codes }
        /** Больше нажатий подряд единственной кнопки ничего не значат. */
        const val TAPS = 3
        /** Единственная кнопка нажата [n] раз подряд; null - один раз, это пуск и пауза. */
        fun taps(n: Int): HeadsetKey? = when (n) { 2 -> NEXT; TAPS -> PREVIOUS; else -> null }
        /** Выбранное ("NEXT=MARK,STOP=NOTHING") для всех кнопок; чего нет или не разобрать - как без настройки. [where] false - и "Где я". */
        fun acts(saved: String, where: Boolean = true): Map<HeadsetKey, HeadsetAct> {
            val own = saved.split(',').associate { it.substringBefore('=') to it.substringAfter('=') }
            return entries.associateWith { k -> HeadsetAct.entries.firstOrNull { it.name == own[k.name] && (where || it != HeadsetAct.WHERE) } ?: k.act }
        }
        fun save(acts: Map<HeadsetKey, HeadsetAct>): String = acts.filter { (k, a) -> a != k.act }.entries.joinToString(",") { (k, a) -> "$k=$a" }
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
    /** Откуда и докуда глава, в которой [offset]: до начала следующей, у последней - до конца книги. */
    fun span(doc: BookDoc, offset: Int): Pair<Int, Int> = (near(doc, offset, 0) ?: 0) to (near(doc, offset, 1) ?: doc.length)
    /** Где кончается [n]-я глава от [offset], считая ту, в которой он; null - столько глав до конца книги нет. */
    fun end(doc: BookDoc, offset: Int, n: Int): Int? = near(doc, offset, n) ?: doc.length.takeIf { near(doc, offset, n - 1) != null }
    /** На сколько глав [to] дальше [from]; оба - номера из [at]. */
    fun between(doc: BookDoc, from: Int, to: Int): Int = real(doc).run { indexOf(to) - indexOf(from) }
    fun starts(doc: BookDoc): Set<Int> = real(doc).map { doc.chapters[it].start }.toSet()
    /** Между абзацами [from] и [to] началась глава. */
    fun crossed(starts: Set<Int>, from: Int, to: Int): Boolean = starts.any { it in from + 1..to }
}

/** Сколько знаков книги звучит за минуту, для оценки оставшегося времени: по словам, которые прошли подряд, вместе с
 * паузами между ними. До минуты звука - прикидка из темпа и [guess], скорости прошлых книг на темпе 1. */
class ReadSpeed(tempo: Float, private val guess: Int = GUESS) {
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

    val perMin: Int get() = (if (ms < 60_000) (guess * tempo).toInt() else (chars * 60_000 / ms).toInt()).coerceAtLeast(1)
    /** Измеренная скорость, приведенная к темпу 1; null - минуты звука еще не было. */
    val base: Int? get() = if (ms < 60_000) null else (perMin / tempo).toInt()
    /** Знаков в минуту на темпе 1; [MIN] - меньше не запоминать: так медленно идут короткие фразы с паузами по [PlayerPrefs.LONG_PAUSE]. */
    internal companion object { const val GUESS = 800; const val MIN = 20 }
}

/** Полоса шторки, в минутах слушателя: на темпе 2 книга вдвое короче, ход для системы всегда 1. Доля всегда равна доле
 * прочитанного, сколько бы ни обещала оценка скорости. Между поправками место ведут часы: система рисует ход так же, и лишних
 * обновлений ей не надо. */
class ShadeBar {
    var durationMs = 0L; private set
    private var pace = 0f
    private var at = 0L
    private var since = 0L
    private var tempo = 0f
    private var moving = false

    /** Место на полосе сейчас, мс. [perMin] - знаков в минуту на темпе [tempo], [moving] - чтение идет. */
    fun place(offset: Int, length: Int, perMin: Int, tempo: Float, moving: Boolean, now: Long): Long {
        val repaced = tempo != this.tempo || abs(perMin - pace) > pace * PACE_SLIP
        if (repaced) { pace = perMin.toFloat(); this.tempo = tempo }
        durationMs = (length * 60_000.0 / pace).toLong()
        val exact = (offset * 60_000.0 / pace).toLong()
        val run = minOf(durationMs, at + now - since)
        at = if (repaced || !moving || !this.moving || abs(exact - run) > SLIP_MS) exact else run
        since = now; this.moving = moving
        return at
    }

    private companion object {
        /** Оценка скорости гуляет: длительность меняется, только когда ошиблись заметно. */
        const val PACE_SLIP = 0.05f
        const val SLIP_MS = 5_000L
    }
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
