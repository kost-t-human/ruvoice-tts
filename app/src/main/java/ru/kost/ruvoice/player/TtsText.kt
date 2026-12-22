package ru.kost.ruvoice.player

import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind

/** Текст абзаца для синтеза. map[i] - смещение в тексте абзаца для символа i текста, map[text.length] - конец. */
class TtsText(val text: String, private val map: IntArray) {
    fun toSource(offset: Int): Int = map[offset.coerceIn(0, text.length)]
}

object TtsTexts {
    // Метка сноски, а не слова ссылки: "[1]", "2", "*", "{IV}", "[а]", "note 5". "здесь" и "главе 5" читаются. Ссылки на разделы ("1.2") разбор в NoteRef не кладет.
    private val markRe = Regex("[^\\p{L}]+|[^\\p{L}\\p{N}]+(?:[IVXLCivxlc]+|\\p{L})[^\\p{L}\\p{N}]*|(?:note|прим\\.?|примечание|сноска)\\s*[0-9]+", RegexOption.IGNORE_CASE)

    /** Текст абзаца с [from]: метки сносок пропускаются, сноски вставляются словами на их место, картинка читается как [image]
     *  ("Иллюстрация.") или "Иллюстрация: <подпись>.",
     *  украшение молчит, правки [edits] этого абзаца подставляются. Вставка и замена отображаются на место в абзаце, где они стоят.
     *  [afterNote]: сноска, метка которой стоит ровно в [from], уже прочитана. */
    fun build(
        para: Para, from: Int, doc: BookDoc, footnotes: Boolean, edits: List<ParaEdit>,
        noteStart: String, noteEnd: String, image: String, afterNote: Boolean = false,
    ): TtsText {
        if (para.kind == ParaKind.IMAGE) {
            val ref = doc.images[para.start]
            if (ref?.decorative == true) return TtsText("", IntArray(1))
            val alt = ref?.spokenAlt().orEmpty()
            val t = if (alt.isEmpty()) image else "${image.dropLast(1)}: $alt" + if (alt.last() in ".!?…。") "" else "."
            return TtsText(t, IntArray(t.length + 1))
        }
        val sb = StringBuilder(); val map = ArrayList<Int>()
        fun put(s: String, src: Int) { sb.append(s); repeat(s.length) { map.add(src) } }
        val src = para.text
        val mine = edits.filter { it.paraStart == para.start && it.fits(src) }
        val labels = para.notes.filter { it.label.isNotEmpty() && src.startsWith(it.label, it.at - it.label.length) && markRe.matches(it.label) }
        val refs = if (footnotes) para.notes.filter { doc.notes[it.id] != null } else emptyList()
        fun note(at: Int) {
            for (r in refs) if (r.at == at && !(afterNote && at == from)) put(" $noteStart ${doc.notes[r.id]!!.joinToString(" ") { it.text }} $noteEnd", at)
        }
        var i = from.coerceIn(0, src.length)
        while (i < src.length) {
            note(i)
            val e = mine.firstOrNull { it.from == i || (i == from && it.from < i && i < it.to) }
            if (e != null) {
                put(e.replacement, i)
                // ponytail: метка внутри правки читается после замены; стык правок не обрабатываем
                for (r in refs) if (r.at > i && r.at < e.to) note(r.at)
                i = e.to.coerceAtLeast(i + 1)
                continue
            }
            val l = labels.firstOrNull { i >= it.at - it.label.length && i < it.at }
            if (l == null) { if (src[i] != '\u00AD') put(src[i].toString(), i); i++; continue }   // мягкий перенос прятал бы слово от замен
            i = l.at
            // "слово [1]." -> "слово.": пробел перед пропавшей меткой не отрывает знак
            if (sb.isNotEmpty() && sb.last() == ' ' && src.getOrNull(i)?.let { it in " .,;:!?…»)" } != false) { sb.setLength(sb.length - 1); map.removeAt(map.size - 1) }
        }
        note(src.length)
        map.add(src.length)
        return TtsText(sb.toString(), map.toIntArray())
    }
}
