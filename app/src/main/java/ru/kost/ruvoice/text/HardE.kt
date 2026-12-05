package ru.kost.ruvoice.text

import android.content.Context
import android.util.Log

/**
 * Твёрдый согласный перед «е» в заимствованиях (assets/hard_e.txt — Викисловарь по ОЭСРЯ-2010, tools/hard_e.py):
 * «энергия» → «энэргия», «тест» → «тэст», «проект» → «проэкт». Модель голоса читает «е» мягко. Применяется после
 * Stress: акцентор, словарь ударений и омографы видят обычное написание («энэрг+ия» на «э»-форме, «интэрнэт» без
 * ударения вовсе). Правила меняют только «е» на «э», длина слова та же, поэтому «+» снимаются и ставятся обратно на
 * свои места; регистр берётся из исходного текста. По словам: «бизнес-план» — маска «бизнес*» ловит первую часть.
 */
class HardE(lines: List<String>) {
    // В файле только целые слова («тест = тэст») и основы («абсент* = абсэнт*»). Через Replacements у основ нет
    // якорного слова, все 882 шли на каждое слово regex-ом: первая фраза процесса компилировала их ~10 с, дальше ~80 мс
    // на фразу. Здесь — словарь слов и словарь основ, самая длинная основа.
    private val words = HashMap<String, String>()
    private val stems = HashMap<String, String>()
    private var maxStem = 0
    // «_кеша = кэша» — только строчными: «Кеша» с заглавной — имя, мягко. Нормализатор опускает регистр, поэтому смотрим в source
    private val lowerOnly = HashSet<String>()

    init {
        for (line in lines) {
            val (k, v) = Replacements.split(line) ?: continue
            val key = k.lowercase().removePrefix("_").also { if (k.startsWith('_')) lowerOnly += it }; val value = v.lowercase().replace("*", "")
            if (key.endsWith('*')) { stems[key.dropLast(1)] = value; maxStem = maxOf(maxStem, key.length - 1) } else words[key] = value
        }
    }

    private val wordRe = Regex("[а-яё+]+", RegexOption.IGNORE_CASE)

    /** source — текст до нормализации (регистр): «_»-слово, которое там стоит с заглавной, не трогаем.
     *  ponytail: одно слово в предложении и с заглавной, и со строчной — оба останутся мягкими, на практике не встречается. */
    fun apply(accented: String, source: String = accented): String {
        val capped = if (lowerOnly.isEmpty()) emptySet() else
            wordRe.findAll(source).map { it.value }.filter { it[0].isUpperCase() }.map { it.lowercase() }.filter { it in lowerOnly }.toSet()
        return wordRe.replace(accented) { m -> word(m.value, capped) }
    }

    private fun rewrite(lower: String, capped: Set<String>): String {
        if (lower in capped) return lower
        words[lower]?.let { return it }
        for (n in minOf(lower.length, maxStem) downTo 1) stems[lower.substring(0, n)]?.let { return it + lower.substring(n) }
        return lower
    }

    private fun word(w: String, capped: Set<String>): String {
        val plus = w.indices.filter { w[it] == '+' }
        val bare = if (plus.isEmpty()) w else w.replace("+", "")
        val out = rewrite(bare.lowercase(), capped)
        if (out.length != bare.length) return w   // правило не сохранило длину — не рискуем
        val cased = StringBuilder(w.length)
        for (i in bare.indices) cased.append(if (bare[i].isUpperCase()) out[i].uppercaseChar() else out[i])
        for (p in plus) cased.insert(p, '+')
        return cased.toString()
    }

    companion object {
        /** Общий на процесс, ставит SileroModels.data(); null — выключено (JVM-тесты без ассета). */
        @Volatile var shared: HardE? = null

        fun open(context: Context): HardE {
            val t = System.nanoTime()
            return HardE(context.assets.open("hard_e.txt").bufferedReader().readLines())
                .also { Log.i("RuVoice", "hard_e.txt: ${(System.nanoTime() - t) / 1_000_000} мс") }
        }
    }
}
