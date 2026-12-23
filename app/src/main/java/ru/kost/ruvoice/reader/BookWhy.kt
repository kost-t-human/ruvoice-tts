package ru.kost.ruvoice.reader

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import ru.kost.ruvoice.DictLines
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.EnglishProxy
import ru.kost.ruvoice.Lists
import ru.kost.ruvoice.Prefs
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SileroModels
import ru.kost.ruvoice.Speaker
import ru.kost.ruvoice.Voices
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.dictLabel
import ru.kost.ruvoice.player.BookSynth
import ru.kost.ruvoice.player.LoopStats
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.PlayerPrefs
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.SkipRule
import ru.kost.ruvoice.player.SkipRules
import ru.kost.ruvoice.player.TtsText
import ru.kost.ruvoice.text.English
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.withMorph
import java.util.concurrent.Executors

/** [Why] книги [doc] с тем голосом, списками и настройками, какие сейчас: их возьмет следующий абзац плеера. Создавать и звать не на
 * главном потоке и с одного. [own] - свой голос книги, если она не открыта, [chess] - ходы ее партий словами; [lists] - списки вместо включенных. */
class BookWhy(ctx: Context, private val doc: BookDoc, private val edits: List<ParaEdit>, private val skips: List<SkipRule>,
              own: String? = null, private val chess: Boolean = PlayerService.chess, private val lists: Lists? = null) {
    private val app = ctx.applicationContext
    private val prefs = Prefs(app)
    private val models = SileroModels.shared(app)
    private val voice = Voices.packs(app).let { p -> Speaker.resolve((if (own == null) PlayerService.bookVoice(app) else PlayerRules.voice(own, PlayerPrefs(app).voice) { Voices.known(app, it) }) ?: Voices.currentName(app), models.data, p) ?: Speaker.default(models.data, p) }
    val lang = voice?.lang ?: "ru"
    private val layer = Layers.of(lang)
    private val silent = skips + PlayerPrefs(app).brackets
    private val book = BookSynth(app, doc, prefs, prefs.sampleRate, { PlayerPrefs(app).footnotes }, { edits }, { null }, LoopStats(), chess = { chess }, skips = { silent })
    private val why = prefs.rules().let { r -> if (doc.chess) r.with("chess", chess) else r }.let { rules ->
        val english = if (rules.on("en_proxy_books") && EnglishProxy.chosen(app, prefs.enEngine) != null) prefs.enMinWords.coerceIn(English.MIN_WORDS, English.MAX_WORDS) else 0
        Why(models.data, models, lists?.dict ?: prefs.userDict(lang), lists?.replacements ?: prefs.replacements(lang), rules, layer, voice?.sym?.allowed ?: models.data.allowed, book.names, english)
    }

    /** Строки своих списков: в системном 100 тысяч. */
    private fun rows(kind: Dicts.Kind, keys: Set<String>, stop: () -> Boolean = { false }) =
        DictRow.find(kind, prefs.langDictFiles(kind, lang).filter { !Dicts.isSystem(Dicts.name(it)) }, keys, layer, stop)

    /** Почему место [p] читается так. */
    fun word(p: Pronounce): Reason {
        val tts = book.text(p.para, 0); val at = Pronounce.at(p.para, edits)
        val r = voice?.pack.withMorph { synchronized(models) { models.ensureStress(voice?.pack); why.word(tts, at, p.range.first, p.range.last + 1) } }
            // пропущено не правилами этой книги - значит настройкой на все книги
            .let { if (it.from.singleOrNull()?.by == Source.Who.SKIP && silent.size > skips.size && SkipRules.spans(p.para, skips).none { s -> p.range.first in s }) Reason("", listOf(Source(Source.Who.BRACKETS))) else it }
        return r.withRows(listOf(p.word) + p.parts, layer) { prefs.langDictFiles(it, lang) }
    }

    private fun fixes(p: Para) = if (p.kind == ParaKind.IMAGE || p.text.isEmpty()) emptyList() else voice?.pack.withMorph { why.fixes(p, book.text(p, 0), Pronounce.at(p, edits)) }

    /** Свое ли: ключи, о которых уже спрашивали. */
    private val own = HashMap<Pair<Dicts.Kind, String>, Boolean>()
    /** Места книги (смещения), которые в абзаце [p] изменили свои строки и правки. */
    fun marks(p: Para): List<IntRange> {
        val all = fixes(p).filter { it.to > it.from }
        for ((kind, l) in all.filter { it.kind != null && (it.kind to it.key) !in own }.groupBy { it.kind!! }) {
            val keys = l.mapTo(HashSet()) { it.key }; val found = rows(kind, keys)
            for (k in keys) own[kind to k] = k in found
        }
        return all.filter { it.kind == null || own[it.kind to it.key] == true }.map { p.start + it.from until p.start + it.to }
    }

    /** Счет по всей книге; [progress] - процент, [stop] - больше не нужен, и ответа нет. */
    fun count(progress: (Int) -> Unit, stop: () -> Boolean): List<FixCount>? {
        val t = FixTally(); var last = -1
        for (p in book.paras) {
            if (stop()) return null
            t.add(p, fixes(p))
            val percent = (p.start * 100L / doc.length.coerceAtLeast(1)).toInt()
            if (percent != last) { last = percent; progress(percent) }
        }
        return t.result { kind, keys -> rows(kind, keys, stop) }.takeIf { !stop() }
    }

    /** Голос русский: о других омографах движок не знает. */
    val hasHomos get() = layer === Layers.RU

    /** Омографы в местах [at] книги, по порядку; то, что книга пропускает, не в счет. [only] - одно это слово. [progress] - процент,
     * [stop] - больше не нужны, и ответа нет. Модели отпускает после каждого слова: книга при этом может читаться. */
    fun homos(at: IntRange, only: String? = null, progress: (Int) -> Unit = {}, stop: () -> Boolean): List<Homo>? {
        val out = ArrayList<Homo>(); var last = -1
        for (p in book.paras) {
            if (p.start !in at || p.kind == ParaKind.IMAGE || p.text.isEmpty()) continue
            if (stop()) return null
            val percent = ((p.start - at.first) * 100L / (at.last - at.first + 1)).toInt()
            if (percent != last) { last = percent; progress(percent) }
            val all = why.homos(p.text).map { it to Pronounce(p, it).word.lowercase() }.filter { only == null || it.second == only }
            if (all.isEmpty()) continue
            val reading = why.Reading(book.text(p, 0)); val known = Pronounce.at(p, edits)
            for ((r, word) in all) {
                if (stop()) return null
                val said = voice?.pack.withMorph { synchronized(models) { models.ensureStress(voice?.pack); why.word(reading, known, r.first, r.last + 1) } }.said?.lowercase()
                if (said == "") continue
                val s = book.sentenceStart(p.start + r.first)
                // правка могла быть на всю фразу: чтение - одно это слово из нее
                out += Homo(word, p.start + r.first, p.start + r.last + 1, said?.split(' ')?.singleOrNull { it.replace("+", "") == word } ?: said, s until book.sentenceEnd(s))
            }
        }
        return out
    }

    /** Места [at] книги, которые [now] - та же книга с другими списками или правками - читает иначе: что изменится и в каких предложениях. */
    fun changes(now: BookWhy, at: IntRange, progress: (Int) -> Unit, stop: () -> Boolean): List<Pair<Change, IntRange>>? {
        val out = ArrayList<Pair<Change, IntRange>>(); var last = -1; val keys = now.lists?.keys.orEmpty()
        for (p in book.paras) {
            if (p.start !in at || p.kind == ParaKind.IMAGE || p.text.isEmpty()) continue
            if (stop()) return null
            val percent = ((p.start - at.first) * 100L / (at.last - at.first + 1)).toInt()
            if (percent != last) { last = percent; progress(percent) }
            voice?.pack.withMorph { Compare.para(why, now.why, book.text(p, 0), now.book.text(p, 0), keys, heavy(stop)) }.mapTo(out) { c -> c to (book.sentenceStart(p.start + c.from) until book.sentenceEnd(book.sentenceStart(p.start + maxOf(c.from, c.to - 1)))) }
        }
        return out.takeIf { !stop() }
    }

    /** Модели на один кусок: книга при этом может читаться. */
    private fun heavy(stop: () -> Boolean) = { f: () -> List<Why.Word> -> if (stop()) emptyList() else synchronized(models) { models.ensureStress(voice?.pack); f() } }

    /** Читает ли [now] слова [text] вне книги так же ([Compare.alone]). После [stop] ответ ничего не значит. */
    fun same(now: BookWhy, text: String, stop: () -> Boolean): Boolean = voice?.pack.withMorph { Compare.alone(why, now.why, text, now.lists?.keys.orEmpty(), heavy(stop)) }

    /** Как слова [words] читаются сами по себе; null - [stop]. */
    fun alone(words: List<String>, stop: () -> Boolean): Map<String, OtherForms.Now>? {
        val mine = Dicts.Kind.values().associateWith { k -> rows(k, words.flatMapTo(HashSet()) { DictRow.keys(k, it, layer) }, stop).keys }
        return words.associateWith { w ->
            if (stop()) return null
            val r = voice?.pack.withMorph { synchronized(models) { models.ensureStress(voice?.pack); why.word(TtsText(w, IntArray(w.length + 1) { it }), emptyList(), 0, w.length) } }
            OtherForms.Now(r.said, mine.any { (k, keys) -> DictRow.keys(k, w, layer).any(keys::contains) }, r.from.any { it.by == Source.Who.ROW || it.by == Source.Who.WORDS || it.by == Source.Who.BOOK }, why.homos(w).isNotEmpty())
        }
    }

    /** Выключенные строки своих списков этого языка. */
    fun off(): List<DictRow> = Dicts.Kind.values().flatMap { k ->
        prefs.langDictFiles(k, lang).filter { !Dicts.isSystem(Dicts.name(it)) && it.exists() }.flatMap { f ->
            f.useLines { l -> l.filter { it.startsWith(Dicts.OFF) }.map { DictRow(k, Dicts.name(f), it.removePrefix(Dicts.OFF)) }.toList() }
        }
    }
}

/** Язык голоса, которым звучит открытая книга. */
internal fun bookLang(ctx: Context) = Speaker.lang(PlayerService.bookVoice(ctx) ?: Voices.currentName(ctx).orEmpty(), Voices.packs(ctx))

/** "з+амок" с ударениями над буквами; слов может быть несколько. */
internal fun accents(said: String) = said.split(' ').joinToString(" ") { w -> w.split('-').joinToString("-", transform = DictLines::accentDisplay) }

/** Строка списка словами: одно ударение - само слово, остальное - что и на что. */
internal fun Context.rowText(kind: Dicts.Kind, line: String): String {
    val (key, said) = (if (kind == Dicts.Kind.STRESS) DictLines.parseStress(line) else DictLines.parseReplace(line)?.let { it.first to it.second }) ?: return line
    if (said.isEmpty() || said.equals("{skip}", true)) return getString(R.string.replace_row_skip_desc, key)
    return if (said.replace("+", "").equals(key, true)) accents(said) else getString(R.string.replace_row_desc, key, accents(said))
}

/** Откуда чтение, словами. Список уже выключили или поправили - остаются "Правила движка". */
internal fun Context.sourceText(s: Source): String = when (s.by) {
    Source.Who.EDIT -> getString(R.string.why_edit); Source.Who.SKIP -> getString(R.string.why_skip); Source.Who.BRACKETS -> getString(R.string.why_brackets); Source.Who.BOOK -> getString(R.string.why_book)
    Source.Who.WORDS -> getString(R.string.why_words); Source.Who.NEURAL -> getString(R.string.why_neural); Source.Who.ENGLISH -> getString(R.string.why_english)
    Source.Who.ROW -> s.row?.let { getString(if (it.own) R.string.why_own else R.string.why_list, dictLabel(it.list), rowText(it.kind, it.line)) } ?: getString(R.string.why_rule)
    Source.Who.RULE -> getString(R.string.why_rule)
}

/** Что на странице изменили свои строки и правки ([ReadingPrefs.markFixes]). Считаются только абзацы, которые показывали, на потоке
 * низкого приоритета; ушли со страницы - ее счет бросает. [ready] - появилось новое. Главный поток. */
class PageFixes(ctx: Context, private val ready: () -> Unit) {
    private val app = ctx.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "page-fixes") }
    private var doc: BookDoc? = null
    private var revision = -1
    /** Начало абзаца - места в нем. */
    private val known = HashMap<Int, List<IntRange>>()
    private var page = IntRange.EMPTY
    private var shown = emptyList<IntRange>()
    /** Номер вопроса: прежний бросает работу. */
    @Volatile private var id = 0
    /** Цепочка чтения; только поток [io]. */
    private var why: BookWhy? = null

    /** Места на странице [at] книги [d]; чего еще не знает - посчитает и позовет [ready]. */
    fun of(d: BookDoc, uri: String, at: IntRange): List<IntRange> {
        val fresh = d !== doc || revision != PlayerService.revision
        if (fresh) { doc = d; revision = PlayerService.revision; known.clear(); io.execute { why = null } }
        if (!fresh && at == page) return shown   // так на каждом прочитанном слове
        page = at; val me = ++id
        val paras = generateSequence(ReaderRules.para(d, at.first)) { p -> (p.start + p.text.length + 1).takeIf { it <= at.last }?.let { ReaderRules.para(d, it) } }.toList()
        shown = paras.flatMap { known[it.start].orEmpty() }
        val todo = paras.filter { it.start !in known }
        if (todo.isNotEmpty()) io.execute {
            for (p in todo) {
                if (id != me) return@execute
                val r = try { (why ?: BookWhy(app, d, PlayerService.store(app).get(uri)?.edits.orEmpty(), PlayerService.mute).also { why = it }).marks(p) }
                    catch (e: Exception) { Log.w("RuVoice", "исправления страницы: ${e.javaClass.simpleName}"); emptyList() }   // в сообщении бывает текст книги
                main.post { if (id == me) { known[p.start] = r; if (p === todo.last()) { page = IntRange.EMPTY; ready() } } }
            }
        }
        return shown
    }

    /** Списки могли смениться без плеера. */
    fun forget() { doc = null }
    fun close() { id++; io.shutdown() }
}
