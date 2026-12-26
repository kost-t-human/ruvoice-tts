package ru.kost.ruvoice

import androidx.annotation.VisibleForTesting
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.Collator
import java.util.Locale
import ru.kost.ruvoice.player.OwnLines
import ru.kost.ruvoice.text.Replacements

/**
 * Раскладка именных списков на диске (без Context, чтобы тестировать на temp-каталоге):
 * `<filesDir>/dicts/stress/<имя>.txt` и `<filesDir>/dicts/replace/<имя>.txt`, имя списка —
 * имя файла без расширения. Формат строк внутри — прежний (DictLines / Replacements).
 * Плюс кодировки и конверсия для обмена с Демагогом.
 */
object Dicts {
    enum class Kind(val dir: String) { STRESS("stress"), REPLACE("replace") }

    /** Где ищет поле «Поиск» на вкладке: только в открытом списке или ещё и в других (все / свои / системный). */
    enum class Scope {
        CURRENT, USER, ALL, SYSTEM;
        /** Входит ли список с таким именем в область поиска (кроме CURRENT — там только открытый). */
        fun covers(name: String) = when (this) { CURRENT -> false; ALL -> true; USER -> !Dicts.isSystem(name); SYSTEM -> Dicts.isSystem(name) }
    }

    const val MAIN = "Основной"
    /** Встроенный список из assets/dicts/<вид>/Системный.txt: не удаляется и не правится, но выключается как остальные. */
    const val SYSTEM = "Системный"
    /** Строки, убранные из системного смахиванием: в чтении не участвует, переживает обновление
     * приложения (сверка по ключу строки, см. [key]), смахивание здесь возвращает строку в системный. */
    const val REMOVED = "Системный удалённые"
    /** Пустой список ударений под имена с вкладки «Проверка»; создаётся при первом запуске, удалять можно. */
    const val NAMES = "Имена"
    private const val MAX_NAME = 60
    /** У каждого потока свой: на Android у него общий буфер без замка, а списки сортируют и вкладка в фоне, и чтение. */
    val COLLATOR: Collator get() = collators.get()!!
    private val collators = object : ThreadLocal<Collator>() { override fun initialValue(): Collator = Collator.getInstance(Locale("ru")) }
    /** По алфавиту [COLLATOR]. Ключи считаются один раз: на ста тысячах строк сравнений полтора миллиона, и каждое разбирало бы слова заново. */
    fun <T> sorted(l: List<T>, name: (T) -> String): List<T> = COLLATOR.let { c -> l.map { c.getCollationKey(name(it)) to it } }.sortedBy { it.first }.map { it.second }
    private val CP1251: Charset = Charset.forName("windows-1251")

    /** Подмена корня списков в тестах: файлы пользователя тест не читает и не пишет. */
    @Volatile @VisibleForTesting var testRoot: File? = null
    fun dir(root: File, kind: Kind): File = File(testRoot ?: root, "dicts/${kind.dir}")
    fun file(root: File, kind: Kind, name: String): File = File(dir(root, kind), "$name.txt")
    fun name(file: File): String = file.name.removeSuffix(".txt")
    /** Системный, его удалённые и системные паков: не правятся, не переименовываются, в «Проверку» не предлагаются. */
    fun isSystem(name: String) = name == SYSTEM || name == REMOVED || packLang(name) != null
    private val PACK_RE = Regex("^$SYSTEM ([a-z]{2,3})$")
    /** Системный список пака не на русском — копия его stress.txt (см. [syncPacks]): «Системный be» → "be". */
    fun packLang(name: String): String? = PACK_RE.find(name)?.groupValues?.get(1)
    fun packName(lang: String) = "$SYSTEM $lang"
    /** Язык голосов, которым читается список: Системный и его удалённые — русский, пака — его, свои — null (всем). */
    fun langOf(name: String): String? = if (name == SYSTEM || name == REMOVED) "ru" else packLang(name)
    /** Списки для голоса на языке [lang]: свои всем, системные — только своему языку. */
    fun forLang(files: List<File>, lang: String) = files.filter { langOf(name(it)).let { l -> l == null || l == lang } }
    /** Идёт ли список в экспорт настроек: системные паков — данные пака (CC BY-SA), не наши; из импорта такое имя
     * ложится под свободным (Prefs.importJson). */
    fun portable(name: String) = packLang(name.trim()) == null
    /** Системный список целиком, как в assets: из него Системный.txt пересобирается без удалённых строк. */
    private fun fullFile(root: File, kind: Kind): File = File(dir(root, kind), "$SYSTEM.full")

    /** Ключ строки для сверки удалённых: слово у ударений, ключ правила («~» и «$» как есть) у замен;
     * null — комментарий или пустая. По ключу, а не по строке целиком: обновление могло поменять
     * ударение или замену, а убранное пользователем слово должно остаться убранным. */
    fun key(kind: Kind, line: String): String? =
        if (kind == Kind.STRESS) DictLines.parseStress(line)?.first?.lowercase() else Replacements.split(line)?.first

    /** Системный.txt = полный системный без строк, чьи ключи есть в «Системный удалённые». Пишет,
     * только если текст поменялся. Без полного файла (до первого installSystem) ничего не делает. */
    @Synchronized fun rebuildSystem(root: File, kind: Kind) {
        val full = fullFile(root, kind).takeIf { it.exists() } ?: return
        val removed = file(root, kind, REMOVED).takeIf { it.exists() }?.readLines()?.mapNotNullTo(HashSet()) { key(kind, it) }.orEmpty()
        val text = full.readText().let { t ->
            if (removed.isEmpty()) t
            else t.split('\n').filter { key(kind, it) !in removed }.joinToString("\n")
        }
        writeIfChanged(file(root, kind, SYSTEM), text)
    }

    /** Чтение и запись своих списков целиком - под этим замком: правят их вкладка настроек, книга и "Проверка", а на разделенном экране и
     * одновременно. Не сам объект: под ним [rebuildSystem] перечитывает системный, главный поток ждал бы его. */
    internal val writing = Any()

    /** Дописать строку в конец списка [name] (нет файла - создать). Возвращает прежний текст для «Отменить», null — файла не было. */
    fun appendLine(root: File, kind: Kind, name: String, line: String): String? = appendLines(root, kind, name, listOf(line))
    /** То же с несколькими: легли все или, если место на диске кончилось, ни одной. В недавние правки идет первая, остальные - из нее. */
    fun appendLines(root: File, kind: Kind, name: String, lines: List<String>): String? = synchronized(writing) {
        val f = file(root, kind, name)
        val before = if (f.exists()) f.readText() else null
        f.parentFile!!.mkdirs()
        replace(f, before.orEmpty() + (if (before.isNullOrEmpty() || before.endsWith("\n")) "" else "\n") + lines.joinToString("") { it + "\n" })
        remember(root, kind, name, lines[0])
        before
    }

    /** Недавняя правка: ключ [key] (как его дает [Dicts.key]) в списке [list]. */
    data class Recent(val list: String, val key: String)
    private const val RECENT = 10
    /** Только ключи и списки, рядом со списками, но не список: в файл настроек не идет. Косой черты в имени списка не бывает. */
    private fun recentFile(root: File, kind: Kind) = File(dir(root, kind), "Недавние.recent")

    /** Последние добавленные и измененные строки своих списков, свежие первыми. Самой строки может уже не быть. */
    fun recent(root: File, kind: Kind): List<Recent> = synchronized(writing) { stored(root, kind).filter { file(root, kind, it.list).exists() } }
    private fun stored(root: File, kind: Kind) =
        recentFile(root, kind).takeIf { it.exists() }?.readLines().orEmpty().filter { '/' in it }.map { Recent(it.substringBefore('/'), it.substringAfter('/')) }

    /** Строка [line] списка [name] записана на место [was] или новой. Порядок строк в списке прежний. */
    fun remember(root: File, kind: Kind, name: String, line: String, was: String? = null) {
        if (isSystem(name)) return
        val key = key(kind, line) ?: return; val old = was?.let { key(kind, it) }
        recents(root, kind) { l -> listOf(Recent(name, key)) + l.filter { it.list != name || it.key != key && it.key != old } }
    }
    /** Правку отменили. */
    fun forget(root: File, kind: Kind, name: String, line: String) { key(kind, line)?.let { k -> recents(root, kind) { it - Recent(name, k) } } }
    /** Список переименовали. */
    fun renamed(root: File, kind: Kind, from: String, to: String) { recents(root, kind) { l -> l.map { if (it.list == from) it.copy(list = to) else it } }; OwnLines.renamed(root, kind, from, to) }

    /** Не записалось - пропала только подсказка, сама правка на диске. */
    private fun recents(root: File, kind: Kind, change: (List<Recent>) -> List<Recent>): Unit = synchronized(writing) {
        try {
            val now = change(stored(root, kind)).filter { file(root, kind, it.list).exists() }.take(RECENT)
            recentFile(root, kind).writeText(now.joinToString("") { "${it.list}/${it.key}\n" })
        } catch (e: IOException) { Log.w("RuVoice", "недавние правки: ${e.javaClass.simpleName}") }
    }

    /** Убрать последнюю строку, равную [line], остальные как есть: «Отменить» для [appendLine]. Ее уже поправили - ничего не делать. */
    fun removeLine(root: File, kind: Kind, name: String, line: String) = removeLines(root, kind, name, listOf(line))
    /** То же с каждой из [lines]. */
    fun removeLines(root: File, kind: Kind, name: String, lines: List<String>): Unit = synchronized(writing) {
        val f = file(root, kind, name).takeIf { it.exists() } ?: return
        val l = f.readText().split('\n').toMutableList(); val n = l.size
        for (line in lines) l.lastIndexOf(line).let { if (it >= 0) { l.removeAt(it); forget(root, kind, name, line) } }
        if (l.size < n) replace(f, l.joinToString("\n"))
    }

    /** Вернуть строку [line] на место [at], с которого ее убрала вкладка: самой вкладки уже нет. */
    fun insertLine(root: File, kind: Kind, name: String, at: Int, line: String): Unit = synchronized(writing) {
        val f = file(root, kind, name).takeIf { it.exists() } ?: return
        replace(f, f.readLines().toMutableList().apply { add(at.coerceAtMost(size), line) }.joinToString("\n"))
    }

    /** С этого начинается выключенная строка своего списка: она остается на своем месте комментарием, и прежние версии ее тоже не читают. */
    const val OFF = "#off "

    /** Выключить строку [line] списка [name] или, с [on], включить снова; одинаковые - все. false - такой строки уже нет. */
    fun switchLine(root: File, kind: Kind, name: String, line: String, on: Boolean): Boolean = synchronized(writing) {
        val f = file(root, kind, name).takeIf { it.exists() } ?: return false
        val was = if (on) OFF + line else line; val now = if (on) line else OFF + line
        val l = f.readText().split('\n')
        if (l.none { it.removeSuffix("\r") == was }) return false
        replace(f, l.joinToString("\n") { if (it.removeSuffix("\r") == was) now else it })
        true
    }

    /** Тот же ли список: вкладка, записывая правку, меняет и переводы строк. */
    private fun alike(a: String, b: String) = a == b || a.trimEnd().lines() == b.trimEnd().lines()

    /** Убрать из списка [name] строки с номерами [drop]; прежний остается рядом копией под именем [copy] или, если занято, похожим - оно и
     * возвращается. [off] выключает копию, зовется до ее появления. null - список уже не [was], ничего не тронуто. */
    fun clean(root: File, kind: Kind, name: String, was: String, drop: Set<Int>, copy: String, off: (String) -> Unit): String? = synchronized(writing) {
        val f = file(root, kind, name).takeIf { it.exists() && alike(it.readText(), was) } ?: return null
        val spare = freeName(root, kind, copy); off(spare)
        replace(file(root, kind, spare), was); replace(f, DictClean.without(was, drop))
        spare
    }

    /** Вернуть список [name] из копии [copy] и убрать ее. false - после чистки (из [was] она дала [now]) список или копию правили, или копии нет:
     * все как есть. */
    fun unclean(root: File, kind: Kind, name: String, was: String, now: String, copy: String): Boolean = synchronized(writing) {
        val f = file(root, kind, name); val spare = file(root, kind, copy)
        if (!f.exists() || !spare.exists() || !alike(f.readText(), now) || !alike(spare.readText(), was)) return false
        replace(f, was); spare.delete()
        true
    }
    /** Список [name] был [was] - станет [now]; тем же возвращают и обратно. false - он уже другой или его нет, ничего не тронуто. */
    fun swap(root: File, kind: Kind, name: String, was: String, now: String): Boolean = synchronized(writing) {
        val f = file(root, kind, name).takeIf { it.exists() && alike(it.readText(), was) } ?: return false
        replace(f, now); true
    }

    /** Через временный файл: не хватило места - прежний цел, а сразу после удачной записи его хватит и на обратную. [sync] раньше
     * переименования: выключился телефон - под именем списка мог бы оказаться пустой файл, а общая папка унесла бы пустоту дальше. */
    internal fun replace(f: File, text: String, sync: Boolean = true) {
        val tmp = File(f.path + ".tmp")
        try { FileOutputStream(tmp).use { it.write(text.toByteArray()); if (sync) it.fd.sync() }; if (!tmp.renameTo(f)) throw IOException("не переименован ${tmp.path}") } finally { tmp.delete() }
    }

    /** Строка системного ушла в «Системный удалённые» (дописывается в конец). */
    fun addRemoved(root: File, kind: Kind, line: String) { appendLine(root, kind, REMOVED, line) }

    /** Убрать из «Системный удалённые» строки с тем же ключом, что у [line]. */
    fun dropRemoved(root: File, kind: Kind, line: String): Unit = synchronized(writing) {
        val f = file(root, kind, REMOVED).takeIf { it.exists() } ?: return
        val k = key(kind, line) ?: return
        replace(f, f.readLines().filter { key(kind, it) != k }.joinToString("") { "$it\n" })
    }

    /** Список целиком; тот же самый не пишется, и место на диске ему не нужно. */
    internal fun writeIfChanged(f: File, text: String) {
        if (!f.exists() || f.length() != text.toByteArray().size.toLong() || f.readText() != text) { f.parentFile!!.mkdirs(); replace(f, text) }
    }

    /** Все списки вида: системный первым, за ним его удалённые, системные паков, остальные по алфавиту (ё на своём
     * месте, см. COLLATOR). Порядок — это и приоритет при слиянии (поздний побеждает), так что свои списки всегда
     * перебивают системные; удалённые в слияние не идут (Prefs.enabledDictFiles). */
    fun files(root: File, kind: Kind): List<File> =
        dir(root, kind).listFiles { f -> f.isFile && f.name.endsWith(".txt") }.orEmpty().sortedWith(ORDER)
    /** Порядок чтения списков. */
    val ORDER: Comparator<File> = compareBy<File> { name(it) != SYSTEM }.thenBy { name(it) != REMOVED }.thenBy { packLang(name(it)) == null }.thenComparator { a, b -> COLLATOR.compare(name(a), name(b)) }

    /** Системные списки паков: `Системный <lang>.txt` — копия stress.txt первого по id пака языка (не ru; русским
     * пакам свои поправки ни к чему — у русского свой Системный). Копия получает mtime источника; копируем, если копии
     * нет или у неё другой размер или mtime (переставили пак, хоть и более старый); списки языков, чей пак удалён, убираем.
     * Переписываем и убираем только свои копии — языки в учёте `Системный.packs`. Список пользователя с таким именем
     * (заведён, пока имя было свободно; любого вида) уходит под свободное имя «Системный be (2)»: иначе копия пака
     * его перезаписала бы, снятие пака удалило, а пока он зовётся так — он только для чтения и не в экспорте.
     * Ошибка диска установку и удаление пака не роняет: в журнал; копия через временный файл, прежняя остаётся целой. */
    @Synchronized fun syncPacks(root: File, packs: List<Pack>) { try {
        val src = packs.filter { it.lang != "ru" }.sortedBy { it.id }
            .mapNotNull { p -> File(p.dir, Packs.STRESS).takeIf { it.isFile }?.let { p.lang to it } }.distinctBy { it.first }.toMap()
        val rec = File(dir(root, Kind.STRESS), "$SYSTEM.packs")
        val owned = (if (rec.isFile) rec.readLines() else emptyList()).filterTo(HashSet()) { it.isNotEmpty() }
        for (kind in Kind.values()) for (f in files(root, kind)) {
            val lang = packLang(name(f)) ?: continue
            // копия от сборки без учёта — байт в байт stress.txt пака — тоже наша
            if (kind == Kind.STRESS && (lang in owned || src[lang]?.readBytes()?.contentEquals(f.readBytes()) == true)) owned += lang
            else if (!f.renameTo(file(root, kind, freeName(root, kind, name(f))))) throw IOException("не переименован ${f.path}")
        }
        for (lang in owned - src.keys) if (file(root, Kind.STRESS, packName(lang)).let { !it.exists() || it.delete() }) owned -= lang
        for ((lang, s) in src) {
            val dst = file(root, Kind.STRESS, packName(lang))
            owned += lang
            if (dst.isFile && dst.length() == s.length() && dst.lastModified() == s.lastModified()) continue
            // через временный файл, как DictCache: сервис в это время мог читать прежнюю копию; недописанный — не оставляем
            dst.parentFile!!.mkdirs()
            val tmp = File(dst.path + ".tmp")
            try { s.copyTo(tmp, overwrite = true); tmp.setLastModified(s.lastModified()); if (!tmp.renameTo(dst)) throw IOException("не переименован ${tmp.path}") } finally { tmp.delete() }
        }
        rec.parentFile!!.mkdirs(); rec.writeText(owned.joinToString("\n"))
    } catch (e: Exception) { Log.e(SileroModels.TAG, "списки паков не обновлены", e) } }

    /** Однократный переезд со старых user_stress.txt / user_replace.txt в списки «Основной».
     * Если замен не было вовсе — «Основной» с предустановками, как раньше при первом запуске. */
    fun migrate(root: File, defaultReplace: String) {
        val dicts = File(root, "dicts")
        if (dicts.isDirectory) return
        for ((old, kind) in listOf("user_stress.txt" to Kind.STRESS, "user_replace.txt" to Kind.REPLACE)) {
            dir(root, kind).mkdirs()
            File(root, old).takeIf { it.exists() }?.renameTo(file(root, kind, MAIN))
        }
        if (files(root, Kind.REPLACE).isEmpty()) file(root, Kind.REPLACE, MAIN).writeText(defaultReplace)
    }

    /** Кладёт (или обновляет после апдейта приложения) системный список; читает assets через [read].
     * Полная копия — в Системный.full, в Системный.txt — она же без удалённых пользователем строк. Под замком: после обновления
     * Prefs создают сразу из нескольких потоков, а временный файл у списка один. */
    @Synchronized fun installSystem(root: File, read: (String) -> String?) {
        File(root, "audit_unsure.txt").delete()  // список «неуверенных» до 0.11.1
        for (kind in Kind.values()) {
            val text = read("dicts/${kind.dir}/$SYSTEM.txt") ?: continue
            writeIfChanged(fullFile(root, kind), text)
            rebuildSystem(root, kind)
        }
    }

    fun validName(name: String): Boolean {
        val t = name.trim()
        return t.isNotEmpty() && t.length <= MAX_NAME && '/' !in t && '\\' !in t
    }

    /** name, если свободно, иначе «name (2)», «name (3)»… Имена системных заняты всегда. */
    fun freeName(root: File, kind: Kind, name: String): String {
        if (!isSystem(name) && !file(root, kind, name).exists()) return name
        // не длиннее, чем берет [validName]: такой список не перенесся бы с настройками
        return generateSequence(2) { it + 1 }.map { " ($it)" }.map { name.take(MAX_NAME - it.length).trimEnd() + it }.first { !file(root, kind, it).exists() }
    }

    /** UTF-8 (BOM срезается); файл в windows-1251, как у Демагога, — cp1251. Пара битых байт на большой UTF-8
     * файл — всё ещё UTF-8 с «�» на их месте: раньше один такой байт превращал весь список в кракозябры. */
    fun decode(bytes: ByteArray): String {
        val body = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) bytes.copyOfRange(3, bytes.size) else bytes
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(body)).toString()
        } catch (e: CharacterCodingException) {
            // у русского текста в cp1251 битая почти каждая буква, у UTF-8 с порчей — единицы на тысячи символов
            val lenient = String(body, Charsets.UTF_8)
            if (lenient.count { it == '�' } * 1000 <= lenient.length) lenient else String(body, CP1251)
        }
    }

    /** Текст импортируемого файла → содержимое списка: переводы строк \n; для ударений строки
     * Демагога «слово=сл+ово» приводятся к «слово сл+ово». */
    fun importText(text: String, kind: Kind): String {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        return lines.joinToString("\n") { importLine(it, kind) }.let { if (it.endsWith("\n")) it else "$it\n" }
    }
    /** Одна строка для [importText]. */
    fun importLine(l: String, kind: Kind): String {
        val t = l.trim()
        return if (kind != Kind.STRESS || t.startsWith("#") || '=' !in t || ' ' in t) l else t.replaceFirst('=', ' ')
    }

    /** Список → файл Демагога: «ключ=замена» без пробелов, CRLF; regex-строки («~») Демагог не
     * понимает — их возвращаем отдельно, чтобы предложить сохранить. Комментарии и пустые
     * строки выбрасываются. */
    fun toDemagog(lines: List<String>, kind: Kind): Pair<String, List<String>> {
        val sb = StringBuilder(); val skipped = ArrayList<String>()
        for (line in lines) {
            if (kind == Kind.STRESS) {
                val (w, v) = DictLines.parseStress(line) ?: continue
                sb.append(w).append('=').append(v).append("\r\n")
            } else {
                val (k, v, isRegex) = DictLines.parseReplace(line) ?: continue
                if (isRegex) { skipped += line; continue }
                sb.append(k).append('=').append(v).append("\r\n")
            }
        }
        return sb.toString() to skipped
    }

    fun demagogBytes(text: String): ByteArray = text.toByteArray(CP1251)
}
