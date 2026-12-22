package ru.kost.ruvoice.player

import android.media.AudioManager
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.BookParser
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.library.LibBook
import ru.kost.ruvoice.library.LibBy
import ru.kost.ruvoice.library.LibRules
import ru.kost.ruvoice.reader.BookRules
import kotlin.math.abs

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

    /** Кнопка гарнитуры не включает книгу поверх чужой читалки: система отдает кнопку сессии того uid, чей звук начался
     * последним, а речь движка идет от нашего. Между кусками читалки бывают паузы, отсюда 3 с. [spokeAt] - SileroTtsService.otherSpokeAt. */
    fun buttonOverSpeech(spokeAt: Long, now: Long): Boolean = now - spokeAt < 3_000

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

    /** Обычные сроки таймера сна, минуты. */
    val TIMER_TERMS = listOf(10, 15, 20, 30, 45, 60, 90, 120)
    private val TERM_GAP = Regex("[,;\\s，；、]+")

    /** Список сроков, который набрал человек или прислал файл настроек: 1-1440 минут, до 12 разных, по возрастанию; null - не годится. */
    fun timerTerms(text: String): List<Int>? {
        val all = text.split(TERM_GAP).filter { it.isNotEmpty() }.map { t -> t.toIntOrNull()?.takeIf { it in 1..24 * 60 } ?: return null }
        return all.distinct().sorted().takeIf { it.size in 1..12 }
    }

    /** Выбранный срок, а если его в списке [terms] нет - ближайший, из двух одинаково близких меньший. Выключенный (0) и до конца главы (-1) не меняются. */
    fun nearestTerm(minutes: Int, terms: List<Int>): Int = if (minutes <= 0) minutes else terms.minBy { abs(it - minutes) }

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
        else BookEntry(uri, title, author, 0, now, emptyList(), null, false, emptyList(), content = content, queue = old?.queue.orEmpty(), order = old?.order ?: 0)

    /** Список после открытия: запись [e], сделанная из прочитанной заранее, вместо прежней и той ([moved]), с которой книга переехала.
     * Отметку "дочитана" могли поставить или снять, пока книга разбиралась. */
    fun opened(all: List<BookEntry>, e: BookEntry, moved: String?): List<BookEntry> {
        val (old, rest) = all.partition { it.uri == e.uri || it.uri == moved }
        val now = old.filter { it.content == e.content }.let { l -> l.firstOrNull { it.uri == e.uri } ?: l.firstOrNull() }
        return rest + e.copy(finishedAt = now?.finishedAt ?: 0)   // записи уже нет - отметку сняли, другой у нее ничего не было
    }

    /** Список после отметки "дочитана" у файла [uri]. Записи нет - книга с тем же содержимым, загруженная с другого телефона или
     * открытая другим путем, переезжает сюда со всем, что в ней есть, а если нет и такой - добавляется [fresh] (null - нечего).
     * [open]: эту книгу держит плеер, и пишет он по ее uri - ее запись остается на месте. */
    fun marked(all: List<BookEntry>, uri: String, fresh: BookEntry?, now: Long, open: String?): List<BookEntry> {
        val old = all.firstOrNull { it.uri == uri } ?: all.firstOrNull { it.content.isNotEmpty() && it.content == fresh?.content && it.uri != open }
        val e = old ?: fresh ?: return all
        return all.filter { it !== old } + e.copy(uri = uri, finishedAt = now)
    }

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

    /** "Начать сначала": места и сна будто не было, отметка "дочитана" снята, прежнее место ждет в недавних (слова список возьмет из
     * книги). [now] в pausedAt: иначе слияние с другим телефоном сочло бы книгу неначатой и вернуло старое место. */
    fun restart(e: BookEntry, now: Long): BookEntry = e.copy(position = 0, view = -1, pausedAt = now, finishedAt = 0, marks = emptyList(), slept = null,
        stoppedByTimer = false, sessionStart = null, places = if (e.position > 0) addPlace(e.places, Place(e.position, now, ""), always = true) else e.places)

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
     * есть под этим или другим uri, узнается по content и остается со своим местом. Свой голос первой из таких книг получает
     * вся пачка: иначе он сменился бы посреди чтения. */
    fun addQueue(all: List<BookEntry>, files: List<Picked>, now: Long): List<BookEntry> {
        val known = all.associateBy { it.content }
        val voice = files.firstNotNullOfOrNull { f -> known[f.content]?.voice?.ifEmpty { null } }.orEmpty()
        val new = files.distinctBy { it.content }.mapIndexed { i, f ->
            (known[f.content]?.copy(uri = f.uri) ?: BookEntry(f.uri, stem(f.name), "", 0, 0, emptyList(), null, false, emptyList(), content = f.content))
                .copy(openedAt = now - i, playing = false, queue = "$now", order = i, voice = voice)
        }
        val uris = new.mapTo(HashSet()) { it.uri }; val contents = new.mapTo(HashSet()) { it.content }
        return all.filter { it.uri !in uris && it.content !in contents } + new
    }

    /** Что читать после [uri]: первая недочитанная дальше в той же пачке; null - пачка кончилась или ее и не было. */
    fun next(all: List<BookEntry>, uri: String): BookEntry? {
        val e = all.firstOrNull { it.uri == uri && it.queue.isNotEmpty() } ?: return null
        return all.filter { it.queue == e.queue && it.order > e.order && !BookRules.finished(it) }.minByOrNull { it.order }
    }

    /** Что предложить после [book]: в той же серии недочитанная с ближайшим большим номером. null - нет ее, у [book] номера нет
     * или этот либо следующий номер стоит у двух книг (две копии, два издания): которая дальше, неясно. */
    fun nextInSeries(book: LibBook, all: List<LibBook>, finished: (LibBook) -> Boolean): LibBook? {
        val at = book.number ?: return null; val series = LibRules.stack(book, LibBy.SERIES).ifEmpty { return null }
        val numbers = all.filter { it.number != null && LibRules.stack(it, LibBy.SERIES) == series }.groupBy { it.number!! }
        if (numbers[at].orEmpty().size > 1) return null
        return numbers.entries.filter { (n, b) -> n > at && !b.all(finished) }.minByOrNull { it.key }?.value?.singleOrNull()
    }

    /** Записи [file] с другого телефона к здешним [local]; та же книга узнается по content. Чужой uri не берется: здесь он
     * не открывается, а номер документа в нем может совпасть с номером другой здешней книги. Место перенесет плеер, узнав
     * по content файл, который выберет человек. */
    fun merge(local: List<BookEntry>, file: List<BookEntry>, now: Long = System.currentTimeMillis()): List<BookEntry> {
        val there = file.filter { it.content.isNotEmpty() }.associate { it.content to it.copy(uri = LOST + it.content, playing = false) }
        val here = local.mapTo(HashSet()) { it.content }
        return local.map { e -> there[e.content]?.let { merge(e, it, now) } ?: e } + there.values.filter { it.content !in here }
    }
    /** Вместо uri у книги с другого телефона, пока ее файл не выбрали здесь. */
    const val LOST = "content://lost/"

    /** Одна книга с двух телефонов: место со всем, что к нему относится, - где читали позже, другое остается в недавних;
     * недавние места, закладки и правки обоих, одна и та же - здешняя. */
    private fun merge(here: BookEntry, there: BookEntry, now: Long): BookEntry {
        val later = readAt(there) > readAt(here)
        val place = if (!later) here else there.copy(uri = here.uri, title = here.title, author = here.author, playing = false, queue = here.queue, order = here.order, openedAt = maxOf(here.openedAt, there.openedAt),
            length = if (there.length > 0) there.length else here.length, tempo = if (there.tempo > 0) there.tempo else here.tempo, voice = there.voice.ifEmpty { here.voice }, pages = here.pages, pagesFor = here.pagesFor)
        // разные закладки на одном смещении бывают после rebase, поэтому сверяются и слова
        val marks = there.bookmarks.filter { t -> here.bookmarks.none { it.offset == t.offset && (it.words == t.words || it.words.isEmpty() || t.words.isEmpty()) } }.distinct()
        val places = places(here.places, there.places)
        val lost = (if (later) here else there).position
        // отметка "дочитана" с другого телефона гаснет, если здесь после нее читали
        val ended = if (place.finishedAt > 0) place.finishedAt else (if (later) here else there).finishedAt.takeIf { it > readAt(place) } ?: 0
        val got = place.copy(finishedAt = ended, bookmarks = if (marks.isEmpty()) here.bookmarks else (here.bookmarks + marks).sortedBy { it.at },
            // уступившее место остается в списке, даже если десять более поздних его вытеснили: время тогда нынешнее. Слова пустые, список возьмет их из книги
            places = if (lost <= 0 || lost == place.position || places.any { it.offset == lost }) places else (places + Place(lost, now, "")).takeLast(PLACES),
            edits = (here.edits + there.edits).distinctBy { listOf(it.paraStart, it.from, it.to, it.word) })
        return if (here.parser == there.parser || got == here) got else got.copy(parser = 0)   // места по разным разборам: сверить при открытии
    }

    /** Запись, сделанная по другой версии разбора: файл тот же, а смещения в нем сдвинулись. Опора - место (недавнее, закладка,
     * начало чтения), чьи слова поблизости стоят ровно один раз: короткая фраза из диалога увела бы не туда. Все прочее
     * сдвигается вместе с ближайшей опорой; нет ни одной - остается как было. */
    fun rebase(e: BookEntry, doc: BookDoc): BookEntry {
        if (e.parser == BookParser.VERSION) return e
        val paras = doc.chapters.flatMap { it.paras }
        // дальше, чем изменилась длина книги, текст не уезжает; запас - на строку, которую разбор переставил
        val room = if (e.length > 0) abs(doc.length - e.length) + 1000 else Int.MAX_VALUE
        // ponytail: каждое место ищется по всей книге: мест десятки, а разбор меняется только с обновлением
        val found = (e.places + e.bookmarks + listOfNotNull(e.sessionStart)).filter { it.words.isNotEmpty() }.distinct().mapNotNull { p ->
            paras.asSequence().flatMap { q -> generateSequence(q.text.indexOf(p.words)) { q.text.indexOf(p.words, it + 1) }.takeWhile { it >= 0 }.map { q.start + it } }
                .filter { abs(it - p.offset) <= room }.take(2).toList().singleOrNull()?.let { p to it }
        }.toMap()
        val now = e.copy(parser = BookParser.VERSION, edits = e.edits.map { if (it.word.isEmpty()) it.copy(word = ParaEdit.UNKNOWN) else it })
        if (found.isEmpty()) return now
        fun shift(o: Int) = found.minByOrNull { abs(it.key.offset - o) }!!.let { it.value - it.key.offset }
        fun by(o: Int) = if (o <= 0) o else (o + shift(o)).coerceIn(0, maxOf(0, doc.length - 1))
        fun at(p: Place) = p.copy(offset = found[p] ?: by(p.offset))
        return now.copy(position = by(e.position), view = by(e.view), marks = e.marks.map { it.copy(offset = by(it.offset)) },
            slept = e.slept?.let { val d = maxOf(shift(it.first), -it.first); it.first + d..it.last + d },
            places = e.places.map(::at).asReversed().distinctBy { it.offset }.asReversed(), bookmarks = e.bookmarks.map(::at).distinct(), sessionStart = e.sessionStart?.let(::at))
    }

    /** Когда книгу последний раз читали: открыть могли в понедельник, а слушать до среды (pausedAt растет все чтение). Ее
     * только выбрали и еще не начинали - 0: пустое место не важнее прочитанного на другом телефоне. */
    fun readAt(e: BookEntry) = if (e.position == 0 && e.pausedAt == 0L && e.view <= 0) 0 else maxOf(e.openedAt, e.pausedAt)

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
    /** Знаков в минуту на темпе 1. */
    internal companion object { const val GUESS = 800 }
}

/** Полоса шторки: книга как запись в темпе 1, ход умножает на темп сама система. Доля всегда равна доле прочитанного, сколько
 * бы ни обещала оценка скорости. Между поправками место ведут часы: система рисует ход так же, и лишних обновлений ей не надо. */
class ShadeBar {
    var durationMs = 0L; private set
    private var pace = 0f
    private var at = 0L
    private var since = 0L
    private var rate = 0f

    /** Место на полосе сейчас, мс. [perMin] - знаков в минуту на темпе 1, [rate] - темп, 0 - стоит. */
    fun place(offset: Int, length: Int, perMin: Float, rate: Float, now: Long): Long {
        val repaced = abs(perMin - pace) > pace * PACE_SLIP
        if (repaced) pace = perMin
        durationMs = (length * 60_000.0 / pace).toLong()
        val exact = (offset * 60_000.0 / pace).toLong()
        val run = minOf(durationMs, at + ((now - since) * rate).toLong())
        at = if (repaced || rate == 0f || rate != this.rate || abs(exact - run) > SLIP_MS) exact else run
        since = now; this.rate = rate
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
