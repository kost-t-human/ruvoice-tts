package ru.kost.ruvoice.reader

import java.io.File
import java.util.Locale

/** По чьим правилам система рвет слова книги. Русских и украинских в Android нет до 13, и слова там не переносились вовсе; из кириллических
 *  есть монгольские (с 7, в их алфавите все русские буквы), болгарские (с 8) и белорусские (с 9). */
object Hyphens {
    private val dir = File("/system/usr/hyphen-data")
    private val files = mapOf("mn" to "mn-cyrl")
    private val instead = mapOf("ru" to listOf("mn"), "uk" to listOf("mn"), "be" to listOf("mn"))
    private val found = HashMap<String, String?>()

    /** Язык, правила которого есть в системе: сам [lang] или замена; null - переносов не будет. Про прочие языки не спрашиваем. */
    fun rules(lang: String): String? = synchronized(found) { found.getOrPut(lang) { rules(lang) { File(dir, "hyph-$it.hyb").exists() } } }
    internal fun rules(lang: String, has: (String) -> Boolean): String? =
        instead[lang].let { other -> if (other == null) lang else (listOf(lang) + other).firstOrNull { has(files[it] ?: it) } }

    fun locale(lang: String): Locale = Locale(rules(lang) ?: lang)
    /** Слова рвутся по чужим правилам. */
    fun borrowed(lang: String) = rules(lang).let { it != null && it != lang }
}
