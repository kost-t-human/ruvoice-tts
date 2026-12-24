package ru.kost.ruvoice.text

/** Темп/высота <prosody> и <emphasis> живут прямо в text как маркеры Marks ({prosody:R:P}, *слово*).
 * en — английский кусок для другого движка (правило en_proxy, English.split). */
data class Segment(val text: String, val breakMs: Int = 0, val paragraph: Boolean = false, val speech: Boolean = false, val en: Boolean = false,
                   /** сноска: у нее бывает свой голос (SynthRequest.aside) */ val aside: Boolean = false) {
    /** [aside] видно, только когда он есть: по этой строке сверяют русский путь (RuPathSnapshotTest). */
    override fun toString() = "Segment(text=$text, breakMs=$breakMs, paragraph=$paragraph, speech=$speech, en=$en${if (aside) ", aside=true" else ""})"
}

object Ssml {
    private val strength = mapOf("x-weak" to 25, "weak" to 75, "medium" to 150, "strong" to 300, "x-strong" to 1000)
    private val rateWords = mapOf("x-slow" to 0.5f, "slow" to 0.8f, "medium" to 1f, "fast" to 1.2f, "x-fast" to 1.5f)
    // Таблица пакета Silero (pitch2value), не показатели SSML-стандарта.
    private val pitchWords = mapOf("x-low" to 0.75f, "low" to 0.85f, "medium" to 1f, "high" to 1.15f, "x-high" to 1.25f, "robot" to 0f)
    private val tagRe = Regex("<\\?.*?\\?>|<(/?)([a-zA-Z]+)([^>]*?)(/?)>")
    private val attrRe = Regex("([a-zA-Z]+)\\s*=\\s*\"([^\"]*)\"")
    private val entityRe = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos);")

    /** Теги → пробелы той же длины: слова остаются на своих смещениях в исходном тексте. */
    fun blankTags(text: String): String = tagRe.replace(text) { " ".repeat(it.value.length) }

    fun isSsml(text: CharSequence): Boolean {
        val t = text.trimStart()
        return t.startsWith("<speak") || t.startsWith("<?xml")
    }

    private fun attrs(s: String) = attrRe.findAll(s).associate { it.groupValues[1] to it.groupValues[2] }

    private fun decode(s: String): String = entityRe.replace(s) { m ->
        when (val e = m.groupValues[1]) {
            "amp" -> "&"
            "lt" -> "<"
            "gt" -> ">"
            "quot" -> "\""
            "apos" -> "'"
            else -> when {
                e.startsWith("#x") -> char(e.substring(2).toIntOrNull(16)) ?: m.value
                e.startsWith("#") -> char(e.substring(1).toIntOrNull()) ?: m.value
                else -> m.value
            }
        }
    }

    fun rateValue(v: String): Float = share(v, rateWords)
    fun pitchValue(v: String): Float = share(v, pitchWords)
    /** Слово, «120%», «+10%» (от обычного) или множитель; непонятное и отрицательное - обычное значение. */
    private fun share(v: String, words: Map<String, Float>): Float {
        val t = v.trim()
        words[t]?.let { return it }
        if (!t.endsWith("%")) return num(t)?.takeIf { it > 0 } ?: 1f
        val n = num(t.dropLast(1)) ?: return 1f
        return ((if (t[0] == '+' || t[0] == '-') 100 + n else n) / 100f).takeIf { it > 0 } ?: 1f
    }
    private fun num(v: String) = v.trim().replace(',', '.').toFloatOrNull()?.takeIf { it.isFinite() }
    /** «500ms», «1.5s», «500» - мс; null - непонятно. */
    private fun pause(v: String): Int? = v.trim().let { t ->
        if (t.endsWith("ms")) num(t.dropLast(2)) else if (t.endsWith("s")) num(t.dropLast(1))?.times(1000) else num(t)
    }?.coerceIn(0f, 60_000f)?.toInt()
    private fun char(code: Int?) = code?.takeIf { Character.isValidCodePoint(it) }?.let { String(Character.toChars(it)) }

    fun parse(text: String): List<Segment> {
        val out = ArrayList<Segment>()
        val buf = StringBuilder()
        var rate = 1f; var pitch = 1f
        val stack = ArrayList<Pair<Float, Float>>()
        // Маркер темпа/высоты ставится перед ближайшим текстом после смены состояния, не сразу
        // за тегом: «Раз.{prosody} Два.» Splitter не разрезал бы по точке.
        var pending = false
        fun marker() = if (rate == 1f && pitch == 1f) "{prosody}" else "{prosody:${Math.round(rate * 100)}:${Math.round(pitch * 100)}}"
        fun append(chunk: String) {
            if (pending && chunk.isNotBlank()) {
                val lead = chunk.length - chunk.trimStart().length
                buf.append(chunk, 0, lead).append(marker()).append(chunk, lead, chunk.length)
                pending = false
            } else buf.append(chunk)
        }
        fun flush(breakMs: Int = 0, paragraph: Boolean = false) {
            if (buf.isNotEmpty() || breakMs > 0 || paragraph) {
                if (buf.isEmpty() && out.isNotEmpty()) {
                    val last = out.removeAt(out.size - 1)
                    out += last.copy(breakMs = last.breakMs + breakMs, paragraph = last.paragraph || paragraph)
                } else out += Segment(buf.toString(), breakMs, paragraph)
                buf.setLength(0)
            }
        }
        var pos = 0
        for (m in tagRe.findAll(text)) {
            append(decode(text.substring(pos, m.range.first))); pos = m.range.last + 1
            val closing = m.groupValues[1] == "/"; val name = m.groupValues[2].lowercase(); val a = attrs(m.groupValues[3])
            when (name) {
                "break" -> flush(breakMs = a["time"]?.let { pause(it) } ?: strength[a["strength"] ?: "medium"] ?: 150)
                "prosody" -> if (closing) { if (stack.isNotEmpty()) { val (r, p) = stack.removeAt(stack.size - 1); rate = r; pitch = p; pending = true } }
                            else { stack += rate to pitch; a["rate"]?.let { rate = rateValue(it) }; a["pitch"]?.let { pitch = pitchValue(it) }; pending = true }
                "emphasis" -> buf.append('*')
                "s" -> if (closing) flush()
                "p" -> if (closing) flush(paragraph = true)
                else -> {}
            }
        }
        append(decode(text.substring(pos, text.length)))
        flush()
        return out.filter { it.text.isNotBlank() || it.breakMs > 0 }
    }
}
