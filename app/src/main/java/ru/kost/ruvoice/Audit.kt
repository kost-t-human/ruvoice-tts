package ru.kost.ruvoice

import android.util.Log
import ru.kost.ruvoice.text.Normalizer
import java.io.File
import java.io.IOException

/**
 * Слова на проверку, вкладка «Проверка»: NAMES — слова с заглавной не в начале предложения (имена,
 * которых модель не знает и ударение в которых угадывает). Список «неуверенных» по вероятности
 * акцентора убран: на именах модель уверена и там, где ошибается (tools/names_confidence.py: 23 ошибки из 69,
 * почти все с вероятностью 1,0). Копятся сервисом при чтении, по одному файлу на список в данных приложения:
 * «слово \t вариант с + \t сколько раз \t кусок фразы [\t h]». Не больше MAX видимых записей, старые
 * вытесняются. Смахнутое слово не удаляется, а прячется (h): при чтении снова не всплывает, в UI
 * его показывает переключатель «Скрытые».
 */
class Audit(private val dir: File) {
    enum class Kind(val file: String) { NAMES("audit_names.txt") }
    class Entry(val word: String, var variant: String, var count: Int, var context: String, var hidden: Boolean = false)

    private val lists = HashMap<Kind, LinkedHashMap<String, Entry>>()
    private val dirty = HashSet<Kind>()

    private fun list(kind: Kind): LinkedHashMap<String, Entry> = lists.getOrPut(kind) {
        val map = LinkedHashMap<String, Entry>()
        val f = File(dir, kind.file)
        if (f.exists()) for (line in f.readLines()) {
            val p = line.split('\t')
            if (p.size >= 4) map[p[0]] = Entry(p[0], p[1], p[2].toIntOrNull() ?: 1, snippet(p[0], p[3]), p.getOrNull(4) == "h")   // snippet — старые записи хранили до 120 знаков
        }
        map
    }

    /** Первое вхождение слова запоминает вариант и фразу, повторы только считаются. [whole] - посчитано по всей книге: ее могли
     * проверять и раньше, прежний счет не растет вдвое. */
    @Synchronized fun add(kind: Kind, word: String, variant: String, context: String, count: Int = 1, whole: Boolean = false) {
        val map = list(kind)
        val e = map[word]
        if (e != null) e.count = if (whole) maxOf(e.count, count) else e.count + count
        else {
            map[word] = Entry(word, variant, count, snippet(word, context))
            while (map.count { !it.value.hidden } > MAX) map.remove(map.entries.first { !it.value.hidden }.key)
        }
        dirty += kind
    }

    @Synchronized fun entries(kind: Kind, hidden: Boolean = false): List<Entry> = list(kind).values.filter { it.hidden == hidden }
    /** Убранная запись - для [restore]. */
    @Synchronized fun remove(kind: Kind, word: String): Entry? = list(kind).remove(word)?.also { dirty += kind; flush() }
    /** «Отменить» для [remove]: собранное с тех пор остается. */
    @Synchronized fun restore(kind: Kind, e: Entry) { list(kind).let { if (e.word !in it) it[e.word] = e }; dirty += kind; later() }
    @Synchronized fun hide(kind: Kind, word: String, hidden: Boolean) { list(kind)[word]?.let { it.hidden = hidden; dirty += kind; later() } }
    /** Убирает видимые или скрытые записи списка. */
    @Synchronized fun clear(kind: Kind, hidden: Boolean = false) { list(kind).values.removeAll { it.hidden == hidden }; dirty += kind; later() }
    /** Места на диске нет - запишется со следующей правкой. */
    private fun later() { try { flush() } catch (e: IOException) { Log.w(SileroModels.TAG, "имена не записаны", e) } }

    /** Файл списка как есть — для экспорта настроек. */
    @Synchronized fun text(kind: Kind): String = body(kind)
    private fun body(kind: Kind) = list(kind).values.joinToString("") { "${it.word}\t${it.variant}\t${it.count}\t${it.context}${if (it.hidden) "\th" else ""}\n" }
    /** Список из экспорта целиком вместо нынешнего. */
    @Synchronized fun load(kind: Kind, text: String) { flush(); Dicts.replace(File(dir, kind.file), text); lists.remove(kind) }

    /** Пишет изменённые списки; сервис зовёт в конце запроса. */
    @Synchronized fun flush() {
        for (kind in dirty) Dicts.replace(File(dir, kind.file), body(kind), sync = false)
        dirty.clear()
    }

    /** Имена: слово с заглавной не первое в предложении и не из словарей. [known] — слова, которые словарь и так знает. */
    fun names(raw: String, accented: String, known: (String) -> Boolean) {
        val stressed = HashMap<String, String>()
        for (m in wordRe.findAll(accented)) { val w = m.value; if ('+' in w) stressed.getOrPut(w.replace("+", "")) { w } }
        for ((low, _) in candidates(raw, known)) stressed[low]?.let { add(Kind.NAMES, low, it, raw) }
    }

    companion object {
        /** Кандидаты в имена: слово в нижнем регистре и его позиция в [raw]. С заглавной не первое в предложении,
         * от трёх букв и двух гласных, не из словарей ([known]). */
        fun candidates(raw: String, known: (String) -> Boolean): Sequence<Pair<String, IntRange>> = sequence {
            var first = true
            for (m in tokenRe.findAll(raw)) {
                val t = m.value
                val letters = t.trim { !it.isLetter() }
                if (letters.isEmpty()) continue // тире, кавычки, цифры — не слово и не конец предложения
                val isName = !first && letters.length >= 3 && letters[0].isUpperCase() && letters.drop(1).all { it in 'а'..'я' || it == 'ё' }
                first = t.trimEnd { it in "\"»)" }.lastOrNull() in ".!?…".toSet()
                if (!isName) continue
                val low = letters.lowercase()
                if (known(low) || low.count { it in VOWELS } < 2) continue
                yield(low to m.range)
            }
        }

        /** Слово знает словарь модели, таблица морфологии или пользовательский список — как имя не собирается. */
        fun known(d: SileroData, userDict: Map<String, String>): (String) -> Boolean =
            { w -> w in d.exceptions || w in d.homodict || w in d.gram || w in userDict || (Normalizer.morph?.tags(w) ?: 0) != 0 }
        const val MAX = 2000
        private const val BEFORE = 24; private const val AFTER = 36

        /** Цитата вокруг первого вхождения слова: ~BEFORE знаков до и AFTER после, по границам слов — в диалоге
         * она соседствует с чипами ударений, длинная выталкивала их за экран. */
        fun snippet(word: String, text: String): String {
            val t = text.replace('\t', ' ').replace('\n', ' ')
            val i = t.indexOf(word, ignoreCase = true).coerceAtLeast(0)
            val a = maxOf(0, i - BEFORE); val b = minOf(t.length, i + word.length + AFTER)
            return t.substring(a, b).let { if (a > 0) it.substringAfter(' ') else it }.let { if (b < t.length) it.substringBeforeLast(' ') else it }
        }
        private const val VOWELS = "аеёиоуыэюя"
        private val wordRe = Regex("[а-яё+]+", RegexOption.IGNORE_CASE)
        private val tokenRe = Regex("\\S+")
    }
}
