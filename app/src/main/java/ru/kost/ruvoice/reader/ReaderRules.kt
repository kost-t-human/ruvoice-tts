package ru.kost.ruvoice.reader

import android.app.ApplicationExitInfo
import android.content.Intent
import ru.kost.ruvoice.R
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Chapter
import ru.kost.ruvoice.book.NoteRef
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.book.PrintPage
import ru.kost.ruvoice.book.Spaces
import ru.kost.ruvoice.book.Term
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.Chapters
import ru.kost.ruvoice.player.Killed
import ru.kost.ruvoice.player.LiveState
import ru.kost.ruvoice.player.Place
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.Trouble
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.round

/** Экран книги: решения без Android. */
object ReaderRules {
    /** Книга стоит там, где ее остановил таймер: есть выбор, откуда читать. */
    fun asleep(s: LiveState): Boolean = !s.playing && s.slept != null && s.offset == s.slept.last

    /** Место, за которым следит экран: читаемое слово, а если play после таймера вернется назад - начало проспанного. */
    fun place(s: LiveState): Int = s.slept?.takeIf { s.asleep }?.first ?: s.offset

    /** Последняя сноска этой главы, мимо которой голос уже прошел к [at]; null - нет такой. */
    fun lastNote(doc: BookDoc, at: Int): String? {
        val from = doc.chapters.getOrNull(Chapters.at(doc, at))?.start ?: return null
        return doc.chapters.filter { it.start in from..at }.flatMap { it.paras }.flatMap { p -> p.notes.filter { p.start + it.at <= at && it.id in doc.notes } }.lastOrNull()?.id
    }

    /** Почему тихо или не так, как просили. Пока чтение идет, старая причина тишины не в счет: сервис держит ее до первого
     * звука. */
    fun trouble(s: LiveState): Trouble? = s.trouble.takeIf { !s.playing || it == Trouble.SLOW || (it == Trouble.VOICE || it == Trouble.OTHER_VOICE) && s.wordEnd > s.offset }

    /** Страница [p] показывает место голоса. На паузе и после шага это начало предложения: началось на прошлой странице - листаем к нему. */
    fun onPage(p: Page, s: LiveState): Boolean = place(s) in p.startOffset until p.endOffset

    /** На странице [p] хотя бы кусок предложения, на котором пауза: пролистнули от его начала к концу - "Играть" и закладка все еще про него. */
    fun partly(p: Page, s: LiveState): Boolean = onPage(p, s) || s.sentence.let { r -> !s.playing && !s.asleep && r != null && r.first < p.endOffset && r.last >= p.startOffset }

    /** "Играть" начнет с видимой страницы [p]: на паузе ее листали ([follow] false), и места голоса на ней нет. */
    fun playsPage(p: Page?, s: LiveState, follow: Boolean): Boolean = !s.playing && !follow && s.uri != null && p != null && !partly(p, s)

    /** Всплывает ли поверх текста кнопка возврата: [over] - PlayerPrefs.backOver. Молчащую книгу читают глазами, там она мешает. */
    fun pops(over: Int, playing: Boolean): Boolean = over == 0 || over == 1 && playing

    /** Вернет ли "Назад" к чтению или на прежнее место, а не закроет книгу: страницу показал поиск ([looked]) или прыгнули в [jumpedAt] (0 - не прыгали), есть
     * куда вернуться ([back]) и [min] минут не вышли; -1 - без срока. */
    fun returns(jumpedAt: Long, now: Long, looked: Boolean, back: Boolean, min: Int): Boolean =
        looked || back && jumpedAt > 0 && (min < 0 || now - jumpedAt < min * 60_000L)

    /** Просить ли разрешение на уведомления: Android 13+, один раз; [muted] - идет тест. */
    fun asksNotify(sdk: Int, granted: Boolean, asked: Boolean, muted: Boolean): Boolean = sdk >= 33 && !granted && !asked && !muted

    private val END = Regex("[.!?…][»”\")]*\\s")
    /** Места [a] и [b] в одном предложении. ponytail: точка в сокращении тоже конец, тогда место просто повторится в списке. */
    fun sameSentence(doc: BookDoc, a: Int, b: Int): Boolean {
        val p = para(doc, minOf(a, b)); val from = minOf(a, b) - p.start; val to = maxOf(a, b) - p.start
        return from >= 0 && to <= p.text.length && !END.containsMatchIn(p.text.substring(from, to))
    }

    private const val DAY_MS = 24 * 60 * 60_000L
    /** Откуда слушали в прошлый раз, если с тех пор прошли сутки: книгу [e] открыли и, может быть, забыли, что было. null - предлагать
     * нечего, в том числе когда дальше читали глазами: место последнего запуска голоса тогда ни при чем. */
    fun lastStart(doc: BookDoc, e: BookEntry, now: Long): Place? = e.sessionStart?.takeIf {
        e.finishedAt == 0L && e.view < 0 && e.pausedAt > 0 && now - PlayerRules.readAt(e) >= DAY_MS && it.offset < e.position && !sameSentence(doc, it.offset, e.position)
    }

    /** Главы для оглавления, номера глав и "Где я" - только отсюда. */
    fun toc(doc: BookDoc): List<Chapter> = doc.toc.filter { it.paras.isNotEmpty() }
    /** Номер главы из [toc] с местом [offset]. */
    fun tocIndex(toc: List<Chapter>, offset: Int): Int = toc.indexOfLast { it.start <= offset }.coerceAtLeast(0)

    /** Внутри главы [i] есть вложенные. */
    fun tocHolds(toc: List<Chapter>, i: Int): Boolean = i + 1 < toc.size && toc[i + 1].level > toc[i].level
    /** Главы, внутри которых лежит [i]. */
    fun tocPath(toc: List<Chapter>, i: Int): Set<Int> {
        var l = toc.getOrNull(i)?.level ?: return emptySet()
        return (i - 1 downTo 0).filterTo(HashSet()) { j -> (toc[j].level < l).also { if (it) l = toc[j].level } }
    }
    /** Номера глав, видных в списке, когда главы [shut] свернуты. */
    fun tocRows(toc: List<Chapter>, shut: Set<Int>): List<Int> {
        var under = Int.MAX_VALUE
        return toc.indices.filter { i -> (toc[i].level <= under).also { if (it) under = if (i in shut) toc[i].level else Int.MAX_VALUE } }
    }

    /** Название главы [i]; без названия - [numbered] от ее номера. */
    fun chapterName(toc: List<Chapter>, i: Int, numbered: (Int) -> String): String = toc[i].title.replace(SPACES, " ").trim().ifEmpty { numbered(i + 1) }

    /** Сколько процентов книги из [length] знаков до места [offset], вниз. */
    fun percent(offset: Int, length: Int): Int = if (length <= 0) 0 else (100L * offset.coerceIn(0, length) / length).toInt()
    /** Первое место, где уже [percent] процентов. */
    fun offsetAt(percent: Double, length: Int): Int = ceil(percent * length / 100).toInt().coerceIn(0, (length - 1).coerceAtLeast(0))
    private val SPACES = Regex("\\s+")
    private val PERCENT = Regex("\\d{1,3}([.,]\\d*)?")
    /** Набранный процент, "43,5" и "43.5"; null - не число от 0 до 100. */
    fun percentTyped(text: String): Double? = text.trim().takeIf(PERCENT::matches)?.replace(',', '.')?.toDouble()?.takeIf { it <= 100 }

    /** Страница бумажного издания, которая идет в [offset]; null - до первой отмеченной. */
    fun printedAt(pages: List<PrintPage>, offset: Int): PrintPage? = pages.lastOrNull { it.offset <= offset }
    /** Набранная страница издания; таких две (два тома в книге) - ближняя к [near]. null - такой нет. */
    fun printedTyped(pages: List<PrintPage>, text: String, near: Int): PrintPage? = text.trim().let { t -> pages.filter { it.label.equals(t, true) } }.minByOrNull { abs(it.offset - near) }

    /** Размер шрифта [size] после щипка, раздвинувшего пальцы в [by] раз: шаг и границы как у ползунка в настройках, дрожание пальцев не в счет. null - прежний. */
    fun pinched(size: Float, by: Float, large: Boolean): Float? =
        if (by.isNaN() || abs(by - 1) < 0.08f) null else (size * by).coerceIn(if (large) 28f else 12f, 64f).let(::round).takeIf { it != size }

    /** Сноска книги: место первой ее метки и текст, с номером спереди. */
    class BookNote(val offset: Int, val text: String)
    /** Сноски, на которые есть метка, по ходу книги; каждая один раз. */
    fun notes(doc: BookDoc, tidy: Boolean): List<BookNote> {
        val seen = HashSet<String>()
        return doc.chapters.flatMap { it.paras }.flatMap { p -> p.notes.mapNotNull { n ->
            val text = doc.notes[n.id]?.joinToString("\n") { if (tidy) Spaces.drop(it.text) else it.text }?.trim()
            if (text.isNullOrEmpty() || !seen.add(n.id)) null else BookNote(mark(p, n), if (n.label.isBlank() || numbered(text, n.label)) text else "${n.label.trim()} $text")
        } }
    }
    /** Место метки сноски [n] в книге: ее начало. */
    fun mark(p: Para, n: NoteRef) = p.start + (n.at - n.label.length).coerceIn(0, (p.text.length - 1).coerceAtLeast(0))

    /** Словарик книги по запросу: само слово, потом начинающиеся с него, другие его формы, потом те, где оно в объяснении. Пустой запрос - весь. */
    fun terms(all: List<Term>, query: String): List<Term> {
        fun fold(s: String) = BookSearch.fold(s).replace("\u0301", "")   // знак ударения
        val q = fold(query).trim(); if (q.isEmpty()) return all
        return all.mapNotNull { t ->
            val w = fold(t.word)
            val rank = if (w == q) 0 else if (w.startsWith(q)) 1 else if (q in w || Pronounce.WORD.findAll(w).any { akin(it.value, q) }) 2 else if (q in fold(t.text)) 3 else null
            rank?.let { it to t }
        }.sortedBy { it.first }.map { it.second }
    }
    // ponytail: формы одного слова по общему началу, без морфологии. Лишнее слово в списке не мешает
    private fun akin(a: String, b: String) = a.commonPrefixWith(b).length.let { n -> val long = maxOf(a.length, b.length); n >= 3 && long - n <= 3 && n * 2 > long }

    /** Что из [all] (название и остальное, где искать) отвечает на [query]: номера, найденное по названию первым. Нужны все слова запроса,
     * каждое с начала слова; не нашлось ничего - еще раз без окончаний. */
    fun find(query: String, all: List<Pair<String, String>>): List<Int> {
        fun plain(s: String) = " " + s.lowercase().replace('ё', 'е').replace(NOT_WORD, " ")
        val words = plain(query).trim().split(' ').filter { it.isNotEmpty() }
        val texts = all.map { (name, rest) -> plain(name).let { it to it + plain(rest) } }
        fun hits(words: List<String>): List<Int> {
            // иероглифы пишут без пробелов: где начало слова, не узнать
            fun String.has() = words.all { w -> (if (Character.isIdeographic(w.codePointAt(0))) w else " $w") in this }
            val (named, other) = texts.indices.filter { texts[it].second.has() }.partition { texts[it].first.has() }
            return named + other
        }
        return if (words.isEmpty()) emptyList() else hits(words).ifEmpty { hits(words.map { if (it.length > 4) it.take(maxOf(4, it.length - 2)) else it }) }
    }
    private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")

    /** Подписи [parts] в шапке шириной [room] и размер шрифта: в строку через точку, а тесно - в две, рвется строка только между частями и без точки на
     * краю. Не вошли и так - мельче, до двух третей [size], а потом без последних. Первые две видны всегда и мельчают до половины. [wide] - ширина
     * текста этим размером. */
    fun headFit(parts: List<String>, room: Float, size: Float, wide: (String, Float) -> Float): Pair<String, Float> {
        for (n in parts.size downTo 1) {
            val least = if (n > 2) size * 2 / 3 else size / 2
            for (s in generateSequence(size) { it - 1 }.takeWhile { it > least } + least) {
                val lines = arrayListOf<String>()
                for (p in parts.take(n)) {
                    val more = lines.lastOrNull()?.let { "$it · $p" }
                    if (more != null && wide(more, s) <= room) lines[lines.size - 1] = more else lines += p
                }
                if (lines.size <= 2 && lines.all { wide(it, s) <= room } || n <= 2 && s == least) return lines.joinToString("\n") to s
            }
        }
        return "" to size
    }

    /** Остаток таймера в минутах, последняя неполная минута - 1. */
    fun minutes(leftMs: Long): Int = ((leftMs + 59_999) / 60_000).toInt()

    /** Остаток таймера с секундами, "19:42"; неполная секунда целая, как минута у [minutes]. */
    fun clock(leftMs: Long): String = ((leftMs + 999) / 1000).let { "%d:%02d".format(Locale.ROOT, it / 60, it % 60) }
    /** То же без секунд: "20", последняя минута "<1". */
    fun clockMin(leftMs: Long): String = minutes(leftMs).let { if (it > 1) "$it" else "<1" }
    /** Через сколько мс остаток на экране станет другим. */
    fun nextTick(leftMs: Long, seconds: Boolean): Long = (leftMs - 1) % (if (seconds) 1000 else 60_000) + 1

    /** Сколько минут читать до конца главы или книги: неполная - целая, дольше получаса - до пяти минут, точнее не угадать. */
    fun leftMin(ms: Long): Int = minutes(ms).let { if (it <= 30) it else Math.round(it / 5f) * 5 }

    /** Чтение оборвал телефон, а не человек, обновление, смена прав или наше падение ([reason] - ApplicationExitInfo). */
    fun killedByPhone(reason: Int): Boolean = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF, ApplicationExitInfo.REASON_CRASH, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_ANR,
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE, ApplicationExitInfo.REASON_PERMISSION_CHANGE, ApplicationExitInfo.REASON_USER_REQUESTED,
        ApplicationExitInfo.REASON_USER_STOPPED, ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE, ApplicationExitInfo.REASON_PACKAGE_UPDATED -> false
        else -> true
    }
    /** Памяти не хватило: настройки батареи не помогут. "MemoryLimiter" - предел памяти приложения в Android 17, причина у него REASON_OTHER. */
    fun outOfMemory(k: Killed): Boolean = k.reason == ApplicationExitInfo.REASON_LOW_MEMORY || "MemoryLimiter" in k.why

    /** Рассказать ли о батарее, пока чтение не оборвалось: один раз, когда слушают уже 10 минут или записывают книгу. */
    fun tellsBattery(told: Boolean, free: Boolean, listenedMs: Long, recording: Boolean, muted: Boolean): Boolean =
        !told && !free && !muted && (recording || listenedMs >= 10 * 60_000)

    /** Читать ли присланное сразу: [on] ([PlayerPrefs.readShared]) - про "Поделиться", а не про "Открыть с помощью" и свой список. */
    fun readsShared(action: String?, on: Boolean): Boolean = on && (action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE)

    /** Где это на телефонах [maker] (Build.MANUFACTURER); null - общих слов хватит. */
    fun batteryPath(maker: String): Int? = when (maker.lowercase(Locale.ROOT)) {
        "samsung" -> R.string.reader_battery_samsung
        "xiaomi", "redmi", "poco" -> R.string.reader_battery_xiaomi
        "huawei", "honor" -> R.string.reader_battery_huawei
        "vivo" -> R.string.reader_battery_vivo
        "realme", "oppo", "oneplus" -> R.string.reader_battery_oppo
        else -> null
    }

    /** 1.25 -> "1,25", 1.0 -> "1". */
    fun tempo(v: Float, locale: Locale): String = DecimalFormat("0.##", DecimalFormatSymbols(locale)).format(v.toDouble())

    /** Темп на сетке 0.05, как у ползунка. */
    fun snapTempo(v: Float): Float = (Math.round(v * 20) / 20f).coerceIn(0.5f, PlayerRules.MAX_TEMPO)

    /** Номер метки [label] уже стоит в начале текста сноски: "[1] Слово", "1. Слово". */
    fun numbered(note: String, label: String): Boolean {
        val n = label.trim { it in "[](){} " }
        val at = note.indexOfFirst { it !in "[({ " }
        return n.isNotEmpty() && note.startsWith(n, at) && note.getOrNull(at + n.length)?.isLetterOrDigit() != true
    }

    /** Голос читает вставленную сноску: место ее метки (как SpeechLoop.inNote - у слов вставки букв книги нет). */
    fun spokenNote(doc: BookDoc, s: LiveState): Int? {
        val p = para(doc, s.offset)
        return s.offset.takeIf { at -> p.notes.any { p.start + it.at == at } && p.text.substring(at - p.start, (s.wordEnd - p.start).coerceIn(at - p.start, p.text.length)).none(Char::isLetterOrDigit) }
    }

    /** Чья сноска (место метки) сейчас на карточке: появляется, пока сноска [spoken] звучит, и стоит, если на ней поставили паузу
     * ([shown] - та же): место при этом уже не на метке, а в начале предложения [here]. Закрытая крестиком [shut] второй раз не лезет. */
    fun noteCard(spoken: Int?, playing: Boolean, shown: Int?, shut: Int?, here: IntRange?): Int? =
        (spoken ?: shown?.takeIf { !playing && noteIn(it, here) })?.takeIf { it != shut && (playing || it == shown) }
    /** Метка [note] стоит в предложении [here], хоть и в самом конце абзаца. */
    fun noteIn(note: Int, here: IntRange?) = here != null && note in here.first..here.last + 1

    /** Начало слова или числа, внутри которого [at]; не внутри - сам [at]. */
    fun wordStart(text: String, at: Int): Int {
        Pronounce.WORD.findAll(text).firstOrNull { at in it.range }?.let { return it.range.first }
        var i = at; while (i in 1 until text.length && text[i].isLetterOrDigit() && text[i - 1].isLetterOrDigit()) i--
        return i
    }
    fun para(doc: BookDoc, offset: Int): Para = doc.paraAt(offset).let { (c, p) -> doc.chapters[c].paras[p] }

    /** Текст куска книги внутри одного абзаца; у иллюстрации - ее описание. */
    fun text(doc: BookDoc, r: IntRange): String {
        val p = para(doc, r.first)
        if (p.kind == ParaKind.IMAGE) return doc.images[p.start]?.spokenAlt().orEmpty()
        val a = (r.first - p.start).coerceIn(0, p.text.length)
        return p.text.substring(a, (r.last + 1 - p.start).coerceIn(a, p.text.length)).trim()
    }

    /** Предложение [r] для пробы голоса, не длиннее [SAMPLE] знаков; null - произносить в нем нечего. */
    fun sample(doc: BookDoc, r: IntRange): String? = PlayerRules.words(text(doc, r), 0, SAMPLE).takeIf { t -> t.any { it.isLetter() } }
    const val SAMPLE = 200

    /** Первые [n] слов с места [offset], чтобы узнать его на слух и на глаз. */
    fun firstWords(doc: BookDoc, offset: Int, n: Int = 6): String {
        val p = para(doc, offset)
        val words = text(doc, offset..(p.start + p.text.length)).split(Regex("\\s+")).filter { it.isNotEmpty() }
        return if (words.size <= n) words.joinToString(" ") else words.take(n).joinToString(" ").trimEnd('.', ',', ';', ':', '-', '—', '–', ' ') + "…"
    }

    /** Сколько мс читать глазами [chars] знаков при [wpm] слов в минуту: слово с пробелом - шесть знаков. Картинке и концу главы - хотя бы три секунды. */
    fun autoMs(chars: Int, wpm: Int): Long = maxOf(3000L, chars * 10_000L / wpm)
    /** Сколько примерно знаков на полном экране [w] x [h] px буквами [px]: свиток едет ровно, что бы на нем ни было. */
    fun screenChars(w: Int, h: Int, px: Float, spacing: Float): Int = (0.8f * w / (px * 0.5f) * h / (px * 1.17f * spacing)).toInt().coerceAtLeast(1)
}
