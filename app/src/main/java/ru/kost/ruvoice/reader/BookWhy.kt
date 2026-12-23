package ru.kost.ruvoice.reader

import android.content.Context
import ru.kost.ruvoice.DictLines
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.EnglishProxy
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
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.player.SkipRule
import ru.kost.ruvoice.text.English
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.withMorph

/** [Why] книги [doc] с тем голосом, списками и настройками, какие сейчас: их возьмет следующий абзац плеера. Создавать и звать не на
 * главном потоке и с одного. */
class BookWhy(ctx: Context, private val doc: BookDoc, private val edits: List<ParaEdit>, skips: List<SkipRule>) {
    private val app = ctx.applicationContext
    private val prefs = Prefs(app)
    private val models = SileroModels.shared(app)
    private val voice = Voices.packs(app).let { p -> Speaker.resolve(PlayerService.bookVoice(app) ?: Voices.currentName(app), models.data, p) ?: Speaker.default(models.data, p) }
    private val lang = voice?.lang ?: "ru"
    private val layer = Layers.of(lang)
    private val book = BookSynth(app, doc, prefs, prefs.sampleRate, { PlayerPrefs(app).footnotes }, { edits }, { null }, LoopStats(), skips = { skips })
    private val why = prefs.rules().let { rules ->
        val english = if (rules.on("en_proxy_books") && EnglishProxy.chosen(app, prefs.enEngine) != null) prefs.enMinWords.coerceIn(English.MIN_WORDS, English.MAX_WORDS) else 0
        Why(models.data, models, prefs.userDict(lang), prefs.replacements(lang), rules, layer, voice?.sym?.allowed ?: models.data.allowed, book.names, english)
    }

    private fun rows(kind: Dicts.Kind, keys: Set<String>, own: Boolean, stop: () -> Boolean = { false }) =
        DictRow.find(kind, prefs.langDictFiles(kind, lang).filter { Dicts.isSystem(Dicts.name(it)) != own }, keys, layer, stop)

    /** Почему место [p] читается так. Системный список читается, только когда своей строки с таким ключом нет: в нем 100 тысяч строк. */
    fun word(p: Pronounce): Reason {
        val tts = book.text(p.para, 0); val at = Pronounce.at(p.para, edits)
        val r = voice?.pack.withMorph { synchronized(models) { models.ensureStress(voice?.pack); why.word(tts, at, p.range.first, p.range.last + 1) } }
        return Reason(r.said, r.from.map { s -> s.kind?.let { k -> s.copy(row = rows(k, setOf(s.key), true)[s.key] ?: rows(k, setOf(s.key), false)[s.key]) } ?: s })
    }

    private fun fixes(p: Para) = if (p.kind == ParaKind.IMAGE || p.text.isEmpty()) emptyList() else voice?.pack.withMorph { why.fixes(p, book.text(p, 0), Pronounce.at(p, edits)) }

    /** Свое ли: ключи, о которых уже спрашивали. */
    private val own = HashMap<Pair<Dicts.Kind, String>, Boolean>()
    /** Места книги (смещения), которые в абзаце [p] изменили свои строки и правки. */
    fun marks(p: Para): List<IntRange> {
        val all = fixes(p).filter { it.to > it.from }
        for ((kind, l) in all.filter { it.kind != null && (it.kind to it.key) !in own }.groupBy { it.kind!! }) {
            val keys = l.mapTo(HashSet()) { it.key }; val found = rows(kind, keys, true)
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
        return t.result { kind, keys -> rows(kind, keys, true, stop) }.takeIf { !stop() }
    }

    /** Выключенные строки своих списков этого языка. */
    fun off(): List<DictRow> = Dicts.Kind.values().flatMap { k ->
        prefs.langDictFiles(k, lang).filter { !Dicts.isSystem(Dicts.name(it)) && it.exists() }.flatMap { f ->
            f.useLines { l -> l.filter { it.startsWith(Dicts.OFF) }.map { DictRow(k, Dicts.name(f), it.removePrefix(Dicts.OFF)) }.toList() }
        }
    }
}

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
    Source.Who.EDIT -> getString(R.string.why_edit); Source.Who.SKIP -> getString(R.string.why_skip); Source.Who.BOOK -> getString(R.string.why_book)
    Source.Who.WORDS -> getString(R.string.why_words); Source.Who.NEURAL -> getString(R.string.why_neural); Source.Who.ENGLISH -> getString(R.string.why_english)
    Source.Who.ROW -> s.row?.let { getString(if (it.own) R.string.why_own else R.string.why_list, dictLabel(it.list), rowText(it.kind, it.line)) } ?: getString(R.string.why_rule)
    Source.Who.RULE -> getString(R.string.why_rule)
}
