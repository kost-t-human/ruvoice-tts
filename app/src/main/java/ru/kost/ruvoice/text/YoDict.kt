package ru.kost.ruvoice.text

import ru.kost.ruvoice.bin.StressBin

/**
 * Словарь бесспорной «ё» (assets/eyo_safe.txt — safe.txt из github.com/e2yo/eyo-kernel, MIT): слово через «е» →
 * то же с «ё». Формат и правила как в eyo: «Ёжиков(а|ой|у|ы)» — формы, «# …» — комментарий, строчное слово
 * подходит и с заглавной («Ежик» в начале фразы), «Ёжиков» с заглавной — только так, «_киёв» — только строчными
 * (Киев — город). Спорные слова (все/всё, небо/нёбо) в safe.txt не входят. Применяется в Stress.accentorPass
 * до модели: слово из словаря получает «ё» и ударение на ней, модель про него не спрашивают.
 */
class YoDict private constructor(private val lookup: (String) -> String?, val size: Int) {
    /** Из строк eyo (тесты); в приложении — таблица «yo» из stress.bin, те же правила (StressBin.yoEntries). */
    constructor(lines: Sequence<String>) : this(StressBin.yoEntries(lines))
    private constructor(map: Map<String, String>) : this({ map[it] }, map.size)
    constructor(table: StressBin.Table) : this({ StressBin.yoRestore(table, it) }, table.size)

    /** Слово с «ё», если оно в словаре, иначе null. Регистр как в тексте. */
    fun restore(word: String): String? = lookup(word)

    companion object {
        /** Общий на процесс, ставит SileroModels.data(); null — словарь выключен (JVM-тесты без ассета). */
        @Volatile var shared: YoDict? = null

        private val wordRe = Regex("[а-яё+]+", RegexOption.IGNORE_CASE)

        /** Правило yo_text («ё» только из текста, жалоба 21.12.2026): «ё» в [text], которой нет в том же слове [original]
         * (там «е»), снова «е». Слова сопоставляются по порядку, ключ — слово без «+» и с «ё» как «е»: «Все знают всё»
         * не путается. Слову без пары в [original] (число словами, склейка из замены) верим. У исправленного слова
         * снимаем «+»: ударение было для «ё» («ос+ёл» → «осел»), его заново поставит акцентор. */
        fun keepTextYo(text: String, original: String): String {
            if ('ё' !in text && 'Ё' !in text) return text
            val queue = HashMap<String, ArrayDeque<String>>()
            for (m in wordRe.findAll(original)) m.value.replace("+", "").let { w -> queue.getOrPut(key(w)) { ArrayDeque() }.addLast(w) }
            return wordRe.replace(text) { m ->
                val bare = m.value.replace("+", "")
                val orig = queue[key(bare)]?.removeFirstOrNull()
                if (orig == null || ('ё' !in bare && 'Ё' !in bare)) return@replace m.value
                val fixed = String(CharArray(bare.length) { i ->
                    val c = bare[i]
                    if ((c == 'ё' || c == 'Ё') && (orig[i] == 'е' || orig[i] == 'Е')) (if (c == 'ё') 'е' else 'Е') else c
                })
                if (fixed == bare) m.value else fixed
            }
        }
        private fun key(w: String) = w.lowercase().replace('ё', 'е')
    }
}
