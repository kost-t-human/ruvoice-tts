package ru.kost.ruvoice

import androidx.annotation.VisibleForTesting
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import ru.kost.ruvoice.bin.StressBin
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.text.Replacements

/** Слитые списки для чтения вместо тех, что на диске ([DictCache.tried]). [keys] - слова, чьи ударения могли стать другими. */
class Lists(val dict: Map<String, String>, val replacements: Replacements, val keys: Set<String> = emptySet())

/**
 * Разобранные словари на процесс: сервис TTS и настройки живут в одном процессе, поэтому
 * один снимок обслуживает и синтез, и прогрев из UI. Снимок привязан к сигнатуре набора
 * файлов (путь, mtime, размер) — правка в настройках или переключение списка меняют её,
 * и следующий запрос пересобирает. Запрос синтеза во время прогрева просто ждёт его.
 */
object DictCache {
    private class Snap<T>(val sig: List<String>, val value: T)
    // снимок на язык голоса: у не-русского набор файлов без русских системных (со своим системным пака), и чередование языков не пересобирало бы
    // русский (замены — до 0,7 с на A32); под замками ниже
    private val stressSnaps = HashMap<String, Snap<Map<String, String>>>()
    private val replaceSnaps = HashMap<String, Snap<Replacements>>()

    private fun sig(files: List<File>) = files.map { "${it.path}|${it.lastModified()}|${it.length()}" }

    /** Файл разобранных ударений в cacheDir: у русского имя прежнее — кэш после обновления не пересобирается. */
    fun diskName(lang: String) = if (lang == "ru") "userdict.bin" else "userdict-$lang.bin"

    // у ударений и замен свои замки: прогрев сервиса разбирает их параллельно
    private val stressLock = Any()
    private val replaceLock = Any()
    private val diskLock = Any()

    /** Как после запуска процесса: разобранного нет, есть только файл на диске. */
    @VisibleForTesting fun forget() { synchronized(stressLock) { stressSnaps.clear() }; synchronized(replaceLock) { replaceSnaps.clear() } }

    /** Слияние включённых списков ударений: при одинаковом слове побеждает более поздний файл. */
    fun stress(files: List<File>, onProgress: ((Int) -> Unit)? = null, disk: File? = null, lang: String = "ru"): Map<String, String> {
        var fresh: String? = null   // подпись, с которой разобранное сейчас ляжет на диск
        val map = parsed(files, onProgress, disk, lang) { fresh = it }
        // Не под stressLock: запись дольше самого разбора, а фраза ждет только его. Списки уже другие - чужого не затирать.
        val tag = fresh; if (disk != null && tag != null) synchronized(diskLock) {
            if (synchronized(stressLock) { stressSnaps[lang]?.value } === map) runCatching { File(disk.path + ".tmp").apply { writeBytes(StressBin.writeStrings(tag, map)) }.renameTo(disk) }
        }
        return map
    }

    private inline fun parsed(files: List<File>, noinline onProgress: ((Int) -> Unit)?, disk: File?, lang: String, fresh: (String) -> Unit): Map<String, String> = synchronized(stressLock) {
        val s = sig(files)
        stressSnaps[lang]?.takeIf { it.sig == s }?.let { return it.value }
        val t = System.nanoTime()
        // Разобранное — ещё и на диске (disk): системный словарь — 100 тыс. строк, ~1,5–2,5 с разбора на A32 в
        // первой фразе после запуска процесса; с диска — mmap и бинарный поиск. Подпись в файле — та же sig.
        // у не-русского в подписи и язык: кэш до Layers.dictWord (апостроф в ключах) иначе подошёл бы к тем же файлам
        val tag = (if (lang == "ru") "" else "$lang dictWord\n") + s.joinToString("\n")
        disk?.takeIf { it.exists() }?.let { f -> runCatching {
            val (fileTag, map) = StressBin.strings(RandomAccessFile(f, "r").channel.use { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) })
            if (fileTag == tag) {
                android.util.Log.i("RuVoice", "словари ударений с диска: ${map.size} слов, ${(System.nanoTime() - t) / 1_000_000} мс")
                onProgress?.invoke(100)
                return map.also { stressSnaps[lang] = Snap(s, it) }
            }
        } }
        val lines = files.flatMap { it.readLines() }
        val map = HashMap<String, String>(lines.size * 2)
        // слово так, как его увидит слой после нормализации («аб'ява» у белорусского — «абява»); у русского как есть
        val layer = Layers.of(lang)
        for ((i, line) in lines.withIndex()) {
            if (onProgress != null && i % 2000 == 0) onProgress(i * 100 / lines.size)
            val (w, v) = DictLines.parseStress(line) ?: continue
            map[layer.dictWord(w.lowercase())] = layer.dictWord(v.lowercase())
        }
        onProgress?.invoke(100)
        android.util.Log.i("RuVoice", "словари ударений: ${lines.size} строк, ${(System.nanoTime() - t) / 1_000_000} мс")
        fresh(tag)
        return map.also { stressSnaps[lang] = Snap(s, it) }
    }

    // без регулярок: на Android Matcher на каждую из ста тысяч строк - секунды
    private fun letter(c: Char) = c.isLetter() || c.isDigit()
    /** Слово через дефис целиком: своё «кому-то» снимает системное «кому-то = к+омуто», а «в кому» не трогает. */
    private val compoundRe = Regex("[\\p{L}\\d]+(?:-[\\p{L}\\d]+)+")

    /** Слова, о которых пользователь сказал сам: ключи своих списков ударений и однословные ключи своих замен. */
    fun userWords(replace: List<File>, stress: List<File>): Set<String> {
        val out = HashSet<String>()
        for (f in stress) if (!Dicts.isSystem(Dicts.name(f))) f.forEachLine { l -> DictLines.parseStress(l)?.let { out += it.first.lowercase() } }
        for (f in replace) if (!Dicts.isSystem(Dicts.name(f))) f.forEachLine { l ->
            Replacements.split(l)?.let { oneWord(it.first) }?.let { out += it }
        }
        return out
    }

    /** Ключ своей замены, если он из одного слова. */
    fun oneWord(key: String): String? = key.removePrefix("$").lowercase().takeIf { k -> k.isNotEmpty() && k[0] != '-' && !k.endsWith('-') && "--" !in k && k.all { it == '-' || letter(it) } }

    /** Остается ли строка системных замен [line], когда о словах [user] пользователь сказал сам. */
    fun keeps(line: String, user: Set<String>): Boolean {
        val k = Replacements.split(line)?.first?.lowercase() ?: return true
        if (k.startsWith("~")) return true
        var i = 0
        while (i < k.length) { if (!letter(k[i])) { i++; continue }; val a = i; while (i < k.length && letter(k[i])) i++; if (k.substring(a, i) in user) return false }
        return '-' !in k || compoundRe.findAll(k).none { it.value in user }
    }

    /** Слияние включённых списков замен: строки всех файлов подряд, дальше Replacements.parse.
     * stress — включённые списки ударений: строка системных замен, в ключе которой слово из своего списка ударений
     * или своей однословной замены, выбрасывается — иначе «потом = п+отом» ставит «+», и словарь ударений слово
     * пропускает, а длинная системная фраза срабатывает раньше короткой своей замены. */
    fun replacements(files: List<File>, onProgress: ((Int) -> Unit)? = null, stress: List<File> = emptyList(), lang: String = "ru"): Replacements = synchronized(replaceLock) {
        val s = sig(files) + sig(stress)
        replaceSnaps[lang]?.takeIf { it.sig == s }?.let { return it.value }
        // 62k строк: ~80 мс чтение + ~350–700 мс разбор на среднем телефоне (аллокации на ART)
        val t = System.nanoTime(); val lines = merged(files, stress)
        val r = Replacements.parse(lines, onProgress?.let { cb -> { done -> cb(if (lines.isEmpty()) 100 else done * 100 / lines.size) } })
        android.util.Log.i("RuVoice", "словари замен: ${lines.size} строк, ${(System.nanoTime() - t) / 1_000_000} мс")
        return r.also { replaceSnaps[lang] = Snap(s, it) }
    }
    private fun merged(files: List<File>, stress: List<File>): List<String> {
        val user = userWords(files, stress)
        return files.flatMap { f ->
            if (user.isEmpty() || Dicts.name(f) != Dicts.SYSTEM) f.readLines()
            else f.readLines().filter { keeps(it, user) }
        }
    }

    /** Чем стали бы списки [stress] и [replace], если бы в [file], одном из них, стоял текст [text]. Ни он, ни снимки чтения не меняются: правка
     * пишется в копию в каталоге [tmp]. [base] - нынешние слитые ударения. */
    fun tried(stress: List<File>, replace: List<File>, file: File, text: String, base: Map<String, String>, tmp: File, lang: String = "ru"): Lists {
        val copy = File(File.createTempFile("try", "", tmp.apply { mkdirs() }).apply { delete(); mkdirs() }, file.name)   // имя прежнее: по нему свои отличают от системных
        try {
            copy.writeText(text)
            fun List<File>.tried() = map { if (it == file) copy else it }
            val replacements = Replacements.parse(merged(replace.tried(), stress.tried()))
            if (file !in stress) return Lists(base, replacements)
            val layer = Layers.of(lang)
            fun words(l: List<String>) = HashMap<String, String>().apply { for (x in l) DictLines.parseStress(x)?.let { (w, v) -> put(layer.dictWord(w.lowercase()), layer.dictWord(v.lowercase())) } }
            val was = words(if (file.exists()) file.readLines() else emptyList()); val now = words(copy.readLines())
            val keys = (was.keys + now.keys).filterTo(HashSet()) { was[it] != now[it] }
            val said = HashMap<String, String>()
            if (keys.isNotEmpty()) for (f in stress.tried()) for ((k, v) in words(f.readLines())) if (k in keys) said[k] = v
            return Lists(Over(base, keys, said), replacements, keys)
        } finally { copy.parentFile!!.deleteRecursively() }
    }

    /** Словарь [base], в котором о словах [about] говорит [said]. Только поиск: size и перебор - одного [base]. */
    private class Over(private val base: Map<String, String>, private val about: Set<String>, private val said: Map<String, String>) : Map<String, String> by base {
        override fun get(key: String) = if (key in about) said[key] else base[key]
        override fun containsKey(key: String) = if (key in about) key in said else base.containsKey(key)
        override fun isEmpty() = said.isEmpty() && base.isEmpty()
    }

    /** Пересобрать снимок языка [lang] в фоне; колбэки зовутся из фонового потока. Возвращает поток —
     * тестам есть что join-ить, UI это не нужно. [disk] - туда же и кэш ударений: иначе после правки его разбирала бы заново первая
     * фраза следующего запуска. */
    fun warm(files: List<File>, kind: Dicts.Kind, onProgress: (Int) -> Unit, onDone: () -> Unit, stressFiles: List<File> = emptyList(),
             lang: String = "ru", disk: File? = null): Thread =
        Thread {
            try { if (kind == Dicts.Kind.STRESS) stress(files, onProgress, disk, lang) else replacements(files, onProgress, stressFiles, lang) }
            catch (e: Throwable) { /* битый файл или нехватка памяти — сервис получит то же исключение при синтезе, тут молчим */ }
            onDone()
        }.apply { start() }
}
