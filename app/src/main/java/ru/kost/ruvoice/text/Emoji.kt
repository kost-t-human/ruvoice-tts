package ru.kost.ruvoice.text

import android.content.Context
import android.util.Log

/**
 * Эмодзи по имени (assets/emoji_ru.tsv — Unicode CLDR, tools/emoji_ru.py): «Привет 😀» → «Привет, широко
 * улыбается». Иначе фильтр символов модели выкидывает эмодзи молча, и в мессенджере теряется смысл. Имя
 * отделяется запятыми от соседних слов, повтор подряд («😂😂😂») читается один раз, U+FE0F не учитывается,
 * тон кожи в имя не входит. Незнакомое (новее таблицы) остаётся фильтру.
 */
class Emoji(lines: Sequence<String>) {
    private val names = HashMap<String, String>()
    private var maxLen = 1

    init {
        for (l in lines) {
            if (l.startsWith("#")) continue
            val tab = l.indexOf('\t')
            if (tab <= 0) continue
            names[l.substring(0, tab)] = l.substring(tab + 1)
            maxLen = maxOf(maxLen, tab)
        }
    }

    val size get() = names.size

    /** Самое длинное эмодзи с позиции [i]: (длина, имя) или null. */
    private fun match(s: String, i: Int): Pair<Int, String>? {
        val c = s[i]
        val maybe = c.code >= 0x2300 || ((c in '0'..'9' || c == '#' || c == '*') && s.getOrNull(i + 1) == KEYCAP)
        if (!maybe) return null
        for (len in minOf(maxLen, s.length - i) downTo 1) names[s.substring(i, i + len)]?.let { return len to it }
        return null
    }

    /** Каждое эмодзи из таблицы заменить на [mark]. */
    fun mark(text: String, mark: String): String = buildString {
        val s = text.replace(VS16, "")
        var i = 0
        while (i < s.length) { val hit = match(s, i); if (hit == null) append(s[i++]) else { append(mark); i += hit.first } }
    }

    fun apply(text: String): String {
        val s = text.replace(VS16, "")
        if (s.none { it.code >= 0x2300 || it == KEYCAP }) return text
        val sb = StringBuilder(s.length + 16)
        var i = 0
        var last: String? = null
        while (i < s.length) {
            val hit = match(s, i)
            if (hit == null) {
                if (!s[i].isWhitespace()) last = null
                sb.append(s[i]); i++
                continue
            }
            i += hit.first
            if (hit.second == last) continue
            val end = sb.trimEnd().length
            if (end > 0 && (sb[end - 1].isLetterOrDigit() || sb[end - 1] in CLOSING)) { sb.setLength(end); sb.append(", ") }
            else if (sb.isNotEmpty() && !sb.last().isWhitespace()) sb.append(' ')
            sb.append(hit.second)
            last = hit.second
            var j = i
            while (j < s.length && s[j] == ' ') j++
            if (j < s.length && (s[j].isLetterOrDigit() || s[j] in OPENING || match(s, j) != null)) { sb.append(", "); i = j }
        }
        return sb.toString().replace(trailingComma, "")
    }

    companion object {
        private const val VS16 = "\uFE0F"
        private const val KEYCAP = '\u20E3'
        private const val CLOSING = "»)\"”"
        private const val OPENING = "«(\"“"
        private val trailingComma = Regex(""",\s*$""")

        /** Общий на процесс, ставит SileroModels.data(); null — правило ничего не делает (JVM-тесты без ассета). */
        @Volatile var shared: Emoji? = null
        /** Белорусские имена (emoji_be.tsv) — для [BelNormalizer]; читаются при первом обращении слоя ([AssetTable]). */
        var be: Emoji? by AssetTable("emoji_be.tsv", ::open)
        /** Украинские имена (emoji_uk.tsv) — для [UkNormalizer]; читаются при первом обращении слоя ([AssetTable]). */
        var uk: Emoji? by AssetTable("emoji_uk.tsv", ::open)

        fun open(context: Context, name: String = "emoji_ru.tsv"): Emoji {
            val t = System.nanoTime()
            return context.assets.open(name).bufferedReader().useLines { Emoji(it) }
                .also { Log.i("RuVoice", "$name: ${it.size} эмодзи, ${(System.nanoTime() - t) / 1_000_000} мс") }
        }
    }
}

/** Таблица ассета [name], нужная только слою своего языка (эмодзи и знаки CLDR be, uk): читается при первом обращении
 * слоя, а не в SileroModels.data() у каждого пользователя — у русского без паков ни разу. [context] ставит
 * SileroModels.data(); пока его нет (JVM-тесты) — только поставленное руками. Поставленное руками (и null) не перечитывается,
 * не открывшийся ассет — тоже: ошибка в журнале, слой читает без таблицы, как без правила. */
class AssetTable<T : Any>(private val name: String, private val open: (Context, String) -> T) {
    @Volatile private var value: T? = null
    @Volatile private var done = false

    operator fun getValue(thisRef: Any?, p: kotlin.reflect.KProperty<*>): T? {
        if (done) return value
        val ctx = context ?: return value
        synchronized(this) {
            if (!done) {
                value = runCatching { open(ctx, name) }.onFailure { e -> Log.e("RuVoice", "$name не открылся", e) }.getOrNull()
                done = true
            }
        }
        return value
    }

    operator fun setValue(thisRef: Any?, p: kotlin.reflect.KProperty<*>, v: T?) = synchronized(this) { value = v; done = true }

    companion object {
        @Volatile var context: Context? = null
    }
}
