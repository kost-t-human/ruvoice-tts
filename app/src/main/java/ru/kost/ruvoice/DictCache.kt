package ru.kost.ruvoice

import androidx.annotation.VisibleForTesting
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.CRC32
import java.util.zip.CheckedOutputStream
import ru.kost.ruvoice.bin.StressBin
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.text.Replacements

/** Слитые списки для чтения вместо тех, что на диске ([DictCache.tried]). [keys] - слова, чьи ударения могли стать другими.
 * [own] и [system] - те же замены порознь: другому движку системные только подсказывают, как прочесть. */
class Lists(val dict: Map<String, String>, val replacements: Replacements, val keys: Set<String> = emptySet(), val own: Replacements = replacements, val system: Replacements? = null)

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
    /** То же у замен. */
    fun replaceName(lang: String) = if (lang == "ru") "userreplace.bin" else "userreplace-$lang.bin"

    // у ударений и замен свои замки: прогрев сервиса разбирает их параллельно
    private val stressLock = Any()
    private val replaceLock = Any()
    private val diskLock = Any()

    /** Как после запуска процесса: разобранного нет, есть только файл на диске. */
    @VisibleForTesting fun forget() { synchronized(stressLock) { stressSnaps.clear() }; synchronized(replaceLock) { replaceSnaps.clear() } }

    /** Слияние включённых списков ударений: при одинаковом слове побеждает более поздний файл. */
    fun stress(files: List<File>, onProgress: ((Int) -> Unit)? = null, disk: File? = null, lang: String = "ru", later: Boolean = false): Map<String, String> {
        var fresh: String? = null   // подпись, с которой разобранное сейчас ляжет на диск
        val map = parsed(files, onProgress, disk, lang) { fresh = it }
        fresh?.let { tag -> keep(disk, later, { synchronized(stressLock) { stressSnaps[lang]?.value } === map }) { it.writeBytes(StressBin.writeStrings(tag, map)) } }
        return map
    }

    /** Разобранное - в файл [disk]. Не под замком разбора: запись дольше его самого, а фраза ждет только его; [later] - и потоку фразы ее не ждать.
     * [same] - списки все те же: чужого не затирать. */
    private fun keep(disk: File?, later: Boolean, same: () -> Boolean, write: (File) -> Unit) {
        if (disk == null) return
        val f = Runnable { synchronized(diskLock) { if (same()) File(disk.path + ".tmp").let { t -> runCatching { write(t); t.renameTo(disk) }.onFailure { t.delete() } } } }
        if (later) Thread(f, "dict-disk").apply { priority = Thread.MIN_PRIORITY }.start() else f.run()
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
    fun replacements(files: List<File>, onProgress: ((Int) -> Unit)? = null, stress: List<File> = emptyList(), lang: String = "ru", disk: File? = null, build: Long = 0,
                     later: Boolean = false): Replacements {
        var fresh: String? = null
        val r = parsedReplace(files, onProgress, stress, lang, disk, build) { fresh = it }
        fresh?.let { tag -> keep(disk, later, { synchronized(replaceLock) { replaceSnaps[lang]?.value } === r }) { writeReplace(it, tag, r) } }
        return r
    }

    private inline fun parsedReplace(files: List<File>, noinline onProgress: ((Int) -> Unit)?, stress: List<File>, lang: String, disk: File?, build: Long,
                                     fresh: (String) -> Unit): Replacements = synchronized(replaceLock) {
        val s = sig(files) + "" + sig(stress)
        replaceSnaps[lang]?.takeIf { it.sig == s }?.let { return it.value }
        val t = System.nanoTime(); fun ms() = (System.nanoTime() - t) / 1_000_000
        // [build] - когда поставлена сборка: новая могла научиться разбирать строки иначе
        val tag = "$build\n" + s.joinToString("\n")
        disk?.takeIf { it.exists() }?.let { f -> runCatching { readReplace(f, tag) }.getOrNull() }?.let { r ->
            android.util.Log.i("RuVoice", "словари замен с диска: ${ms()} мс")
            onProgress?.invoke(100)
            return r.also { replaceSnaps[lang] = Snap(s, it) }
        }
        // 62k строк: ~80 мс чтение + ~350–700 мс разбор на среднем телефоне (аллокации на ART)
        val lines = merged(files, stress)
        val r = Replacements.parse(lines, onProgress?.let { cb -> { done -> cb(if (lines.isEmpty()) 100 else done * 100 / lines.size) } })
        android.util.Log.i("RuVoice", "словари замен: ${lines.size} строк, ${ms()} мс")
        fresh(tag)
        return r.also { replaceSnaps[lang] = Snap(s, it) }
    }

    /** Замены, подпись, ее длина и сумма всего файла. */
    private fun writeReplace(f: File, tag: String, r: Replacements) = CheckedOutputStream(f.outputStream(), CRC32()).use { sum ->
        val out = DataOutputStream(BufferedOutputStream(sum, 1 shl 16)); val t = tag.toByteArray()
        r.store(out); out.write(t); out.writeInt(t.size); out.flush()
        out.writeLong(sum.checksum.value); out.flush()
    }
    /** null - файл от других списков или порченый: чтение берет строки по местам из него, проверить надо до того. */
    private fun readReplace(f: File, tag: String): Replacements? {
        val a = f.readBytes(); val b = ByteBuffer.wrap(a); val t = tag.toByteArray(); val end = a.size - 12 - t.size
        if (end < 4 || b.getInt(a.size - 12) != t.size || !t.indices.all { a[end + it] == t[it] }) return null
        if (b.getLong(a.size - 8) != CRC32().apply { update(a, 0, a.size - 8) }.value) return null
        return Replacements.stored(b, end)
    }
    private fun merged(files: List<File>, stress: List<File>): List<String> {
        val user = userWords(files, stress)
        return files.flatMap { f ->
            if (user.isEmpty() || Dicts.name(f) != Dicts.SYSTEM) f.readLines()
            else f.readLines().filter { keeps(it, user) }
        }
    }

    /** [split] - собрать и [Lists.own] с [Lists.system]: это еще один разбор всех строк, а нужны они только другому движку.
     * Чем стали бы списки [stress] и [replace], если бы в [file], одном из них, стоял текст [text]. Ни он, ни снимки чтения не меняются: правка
     * пишется в копию в каталоге [tmp]. [base] - нынешние слитые ударения. */
    fun tried(stress: List<File>, replace: List<File>, file: File, text: String, base: Map<String, String>, tmp: File, lang: String = "ru", split: Boolean = false): Lists {
        val copy = File(File.createTempFile("try", "", tmp.apply { mkdirs() }).apply { delete(); mkdirs() }, file.name)   // имя прежнее: по нему свои отличают от системных
        try {
            copy.writeText(text)
            fun List<File>.tried() = map { if (it == file) copy else it }
            val replacements = Replacements.parse(merged(replace.tried(), stress.tried()))
            fun part(system: Boolean) = Replacements.parse(merged(replace.tried().filter { Dicts.isSystem(Dicts.name(it)) == system }, stress.tried()))
            val own = if (split) part(false) else replacements; val system = if (split) part(true) else null
            if (file !in stress) return Lists(base, replacements, own = own, system = system)
            val layer = Layers.of(lang)
            fun words(l: List<String>) = HashMap<String, String>().apply { for (x in l) DictLines.parseStress(x)?.let { (w, v) -> put(layer.dictWord(w.lowercase()), layer.dictWord(v.lowercase())) } }
            val was = words(if (file.exists()) file.readLines() else emptyList()); val now = words(copy.readLines())
            val keys = (was.keys + now.keys).filterTo(HashSet()) { was[it] != now[it] }
            val said = HashMap<String, String>()
            if (keys.isNotEmpty()) for (f in stress.tried()) for ((k, v) in words(f.readLines())) if (k in keys) said[k] = v
            return Lists(Over(base, keys, said), replacements, keys, own, system)
        } finally { copy.parentFile!!.deleteRecursively() }
    }

    /** Словарь [base], в котором о словах [about] говорит [said]. Только поиск: size и перебор - одного [base]. */
    private class Over(private val base: Map<String, String>, private val about: Set<String>, private val said: Map<String, String>) : Map<String, String> by base {
        override fun get(key: String) = if (key in about) said[key] else base[key]
        override fun containsKey(key: String) = if (key in about) key in said else base.containsKey(key)
        override fun isEmpty() = said.isEmpty() && base.isEmpty()
    }

    /** Пересобрать снимок языка [lang] в фоне; колбэки зовутся из фонового потока. Возвращает поток —
     * тестам есть что join-ить, UI это не нужно. [disk] - туда же и кэш на диск: иначе после правки списки разбирала бы заново первая
     * фраза следующего запуска. [then] - после [onDone], тем же потоком. */
    fun warm(files: List<File>, kind: Dicts.Kind, onProgress: (Int) -> Unit, onDone: () -> Unit, stressFiles: List<File> = emptyList(),
             lang: String = "ru", disk: File? = null, build: Long = 0, then: () -> Unit = {}): Thread =
        Thread {
            try { if (kind == Dicts.Kind.STRESS) stress(files, onProgress, disk, lang) else replacements(files, onProgress, stressFiles, lang, disk, build) }
            catch (e: Throwable) { /* битый файл или нехватка памяти — сервис получит то же исключение при синтезе, тут молчим */ }
            onDone()
            try { then() } catch (e: Throwable) { /* то же */ }
        }.apply { start() }
}
