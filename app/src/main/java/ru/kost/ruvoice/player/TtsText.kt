package ru.kost.ruvoice.player

import ru.kost.ruvoice.book.Spaces
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.reader.Pronounce

/** Текст абзаца для синтеза. map[i] - смещение в тексте абзаца для символа i текста, map[text.length] - конец. [notes] - где в [text]
 * сноски вместе со словами вокруг них. */
class TtsText(val text: String, private val map: IntArray, val notes: List<IntRange> = emptyList()) {
    fun toSource(offset: Int): Int = map[offset.coerceIn(0, text.length)]
    /** Знак книги сразу за меткой сноски («слово[1]»): место у него то же, что у вставленной сноски, и плеер принял бы его за нее. */
    fun signAtNote(p: Para, start: Int, end: Int): Boolean = (start until end).none { text[it].isLetterOrDigit() } && p.notes.any { it.at == toSource(start) }
    /** Есть ли в нем слова из куска абзаца [r]: молчат скобки, правки и правила "не читать". */
    fun says(r: IntRange): Boolean = text.indices.any { map[it] in r && text[it].isLetterOrDigit() }
}

object TtsTexts {
    // Метка сноски, а не слова ссылки: "[1]", "2", "*", "{IV}", "[а]", "note 5". "здесь" и "главе 5" читаются. Ссылки на разделы ("1.2") разбор в NoteRef не кладет.
    private val markRe = Regex("[^\\p{L}]+|[^\\p{L}\\p{N}]+(?:[IVXLCivxlc]+|\\p{L})[^\\p{L}\\p{N}]*|(?:note|прим\\.?|примечание|сноска)\\s*[0-9]+", RegexOption.IGNORE_CASE)

    /** Метки сносок, которые не читаются. */
    internal fun labels(p: Para) = p.notes.filter { it.label.isNotEmpty() && p.text.startsWith(it.label, it.at - it.label.length) && markRe.matches(it.label) }

    /** Текст абзаца с [from]: метки сносок пропускаются, сноски вставляются словами на их место, картинка читается как [image]
     *  ("Иллюстрация.") или "Иллюстрация: <подпись>.",
     *  украшение молчит, правки [edits] этого абзаца и всей книги подставляются. Вставка и замена отображаются на место в абзаце, где они стоят.
     *  [afterNote]: сноска, метка которой стоит ровно в [from], уже прочитана.
     *  Куски по правилам [skips] пропускаются вместе со своими сносками; остались от абзаца одни знаки - пропускаются и они.
     *  [tidy]: без лишних пробелов книги ([Spaces]). [noteStart] или [noteEnd] пустое - сноску от фразы отделяет точка; [image] пустое -
     *  картинка молчит, [caption] false - без подписи. */
    fun build(
        para: Para, from: Int, doc: BookDoc, footnotes: Boolean, edits: List<ParaEdit>,
        noteStart: String, noteEnd: String, image: String, afterNote: Boolean = false, skips: List<SkipRule> = emptyList(), tidy: Boolean = false, caption: Boolean = true,
    ): TtsText {
        if (para.kind == ParaKind.IMAGE) {
            val ref = doc.images[para.start]
            if (ref?.decorative == true || image.isEmpty()) return TtsText("", IntArray(1))
            val alt = if (caption) ref?.spokenAlt().orEmpty() else ""
            val t = if (alt.isEmpty()) image else "${image.dropLast(1)}: $alt" + if (alt.last() in ".!?…。") "" else "."
            return TtsText(t, IntArray(t.length + 1))
        }
        val sb = StringBuilder(); val map = ArrayList<Int>(); val spans = ArrayList<IntRange>()
        fun put(s: String, src: Int) { sb.append(s); repeat(s.length) { map.add(src) } }
        val src = para.text; val seen = if (tidy) Spaces.hide(src) else src
        val whole = edits.filter { it.whole }   // в сносках действуют только они
        val mine = Pronounce.at(para, edits)
        val labels = labels(para)
        val mute = SkipRules.spans(para, skips)
        val refs = if (footnotes) para.notes.filter { r -> doc.notes[r.id] != null && mute.none { r.at - 1 in it } } else emptyList()
        // "слово [1]." -> "слово.": пробел перед пропавшим не отрывает знак
        fun close(i: Int) { if (sb.isNotEmpty() && sb.last() == ' ' && src.getOrNull(i)?.let { it in " .,;:!?…»)" } != false) { sb.setLength(sb.length - 1); map.removeAt(map.size - 1) } }
        fun said(p: Para) = whole.let { if (it.isEmpty()) p.text else Pronounce.at(p, it).sortedByDescending { e -> e.from }.fold(p.text) { t, e -> t.replaceRange(e.from, e.to, e.replacement) } }
        /** Край сноски: слово [w], а без него - точка, если там ее нет. */
        fun edge(w: String, at: Int) { if (w.isNotEmpty()) put(" $w", at) else if (sb.isNotEmpty() && sb.last().let { it.isLetterOrDigit() || it in ")]\"»”" }) put(".", at) }
        fun note(at: Int) {
            for (r in refs) if (r.at == at && !(afterNote && at == from)) {
                if (noteStart.isEmpty()) edge("", at)   // точка - книге, а не сноске
                val s = sb.length; if (noteStart.isNotEmpty()) edge(noteStart, at)
                put(" " + doc.notes[r.id]!!.joinToString(" ") { if (tidy) Spaces.drop(said(it)) else said(it) }, at); edge(noteEnd, at)
                spans += s until sb.length
            }
        }
        var i = from.coerceIn(0, src.length)
        while (i < src.length) {
            note(i)
            val m = mute.firstOrNull { i in it }
            if (m != null) {
                i = m.last + 1; close(i)
                if (src.getOrNull(i) == '.' && sb.isNotEmpty() && sb.last() in ".!?…") i++   // "Ушел. (Смех)."
                continue
            }
            val e = mine.firstOrNull { it.from == i || (i == from && it.from < i && i < it.to) }
            if (e != null) {
                put(e.replacement, i)
                // ponytail: метка внутри правки читается после замены; стык правок не обрабатываем
                for (r in refs) if (r.at > i && r.at < e.to) note(r.at)
                i = e.to.coerceAtLeast(i + 1)
                continue
            }
            val l = labels.firstOrNull { i >= it.at - it.label.length && i < it.at }
            if (l == null) { if (src[i] != '\u00AD' && seen[i] != Spaces.HIDDEN) put(if (src[i] == '\t') " " else src[i].toString(), i); i++; continue }   // мягкий перенос прятал бы слово от замен
            i = l.at; close(i)
        }
        note(src.length)
        if (mute.isNotEmpty() && sb.none { it.isLetterOrDigit() }) return TtsText("", intArrayOf(src.length))
        map.add(src.length)
        return TtsText(sb.toString(), map.toIntArray(), spans)
    }
}
