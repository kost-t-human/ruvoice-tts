package ru.kost.ruvoice

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import ru.kost.ruvoice.book.BookChoice
import ru.kost.ruvoice.book.BookError
import ru.kost.ruvoice.player.BookRecorder
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/** Очередь "Несколько книг" (вкладка "Проверка"): что разметить, куда и как. [folder] - папка для копий, "" - еще не выбрана.
 * [ownRead] - право читать ее взяли мы. [stop] - почему встала; null, а книги еще ждут - идет или умер
 * процесс. */
data class AccentQueue(val look: BookAccent.Look, val txt: Boolean, val books: List<Item>, val folder: String = "", val ownRead: Boolean = false, val stop: Stop? = null) {
    enum class Step { WAIT, DONE, FAILED }
    /** [PAUSED] - остановил человек, [FOLDER] - папка не отвечает, [TIME] - вышло время службы (Android 15), [OTHER] - службу не дали. */
    enum class Stop { PAUSED, FOLDER, NO_SPACE, TIME, OTHER }
    /** [out] - имя копии, у готовой - с номером, если он понадобился. [own] - право читать [uri] взяли мы. [why] - причина неудачи
     * ([AccentRun.reason]), [detail] - подробность к ней. [tries] - сколько раз начинали: каждый раз, кроме последнего, умирал процесс.
     * [planned] - под каким именем копия сейчас кладется в папку, [doc] - начатый для нее документ: он наш и с огрызком. */
    data class Item(val uri: String, val name: String, val out: String, val own: Boolean = false, val step: Step = Step.WAIT, val why: String = "", val detail: String = "", val tries: Int = 0, val planned: String = "", val doc: String = "")

    /** Первая из ждущих, -1 - все. */
    val next: Int get() = books.indexOfFirst { it.step == Step.WAIT }
    val done: Int get() = books.count { it.step == Step.DONE }
    val failed: List<Item> get() = books.filter { it.step == Step.FAILED }

    /** Неудачные - снова в очередь. */
    fun again() = copy(stop = null, books = books.map { if (it.step == Step.FAILED) it.copy(step = Step.WAIT, why = "", detail = "", tries = 0) else it })

    fun save(dir: File) {
        val all = JSONArray()
        for (b in books) all.put(JSONObject().put("uri", b.uri).put("name", b.name).put("out", b.out).put("own", b.own).put("step", b.step.name).put("why", b.why).put("detail", b.detail).put("tries", b.tries).put("planned", b.planned).put("doc", b.doc))
        val json = JSONObject().put("plus", look.plus).put("hardE", look.hardE).put("abbr", look.abbr).put("homoOnly", look.homoOnly).put("txt", txt).put("folder", folder)
            .put("ownRead", ownRead).put("stop", stop?.name.orEmpty()).put("books", all)
        dir.mkdirs()
        val tmp = File(dir, "$NAME.tmp")
        FileOutputStream(tmp).use { it.write("$json".toByteArray()); it.fd.sync() }
        if (!tmp.renameTo(File(dir, NAME))) throw IOException("rename")
    }

    companion object {
        private const val NAME = "queue"
        /** null - очереди нет или не разобрать. */
        fun read(dir: File): AccentQueue? = try { JSONObject(File(dir, NAME).readText()).run {
            val all = getJSONArray("books")
            AccentQueue(BookAccent.Look(getBoolean("plus"), getBoolean("hardE"), getBoolean("abbr"), getBoolean("homoOnly")), getBoolean("txt"),
                List(all.length()) { all.getJSONObject(it).run { Item(getString("uri"), getString("name"), getString("out"), getBoolean("own"), Step.valueOf(getString("step")), getString("why"), getString("detail"), getInt("tries"), getString("planned"), getString("doc")) } },
                getString("folder"), getBoolean("ownRead"), getString("stop").takeIf { it.isNotEmpty() }?.let(Stop::valueOf))
        } } catch (e: IOException) { null } catch (e: JSONException) { null } catch (e: IllegalArgumentException) { null }

        private val BAD = Regex("[\\p{Cc}\\\\/:*?\"<>|]")
        private const val NAME_BYTES = 180
        /** Имя, которое примет и карта: без запрещенных знаков и с запасом до 255 байт на "(ударения)", номер и ".tmp". */
        fun clean(name: String): String {
            var s = name.replace(BAD, "_").trim()
            while (s.toByteArray().size > NAME_BYTES) s = s.dropLast(if (s.last().isLowSurrogate()) 2 else 1)
            return s
        }
        /** [name] или, если занято, с номером: "Мост (1).fb2". Память телефона регистра не различает. Свободно и место временного файла. */
        fun free(name: String, taken: Collection<String>): String {
            val all = taken.mapTo(HashSet()) { it.lowercase() }; val dot = name.lastIndexOf('.').let { if (it < 0) name.length else it }
            return generateSequence(0) { it + 1 }.map { if (it == 0) name else "${name.substring(0, dot)} ($it)${name.substring(dot)}" }
                .first { it.lowercase() !in all && (it + AccentRun.TMP).lowercase() !in all }
        }
    }
}

/** Папка для копий. Все бросает исключение, если она не отвечает. */
interface AccentPlace {
    /** Имя - ключ документа. */
    fun list(): Map<String, String>
    fun open(id: String): InputStream
    /** Новый пустой файл, прежних не трогает. */
    fun create(name: String): String
    fun write(id: String, from: File)
    /** false - не вышло или папка этого не умеет. */
    fun rename(id: String, name: String): Boolean
    fun delete(id: String)
}

/** Один проход по очереди [q] до конца или до остановки, на своем потоке; ход пишется в [dir]. [mark] размечает книгу в файл,
 * false - прервали; ее исключение - неудача книги, и очередь идет дальше. Готовое сперва целиком лежит в [dir], потом копируется в
 * папку под временным именем и переименовывается. [done] - книга больше не нужна, [changed] - очередь сменилась. */
class AccentRun(private val dir: File, q: AccentQueue, private val place: AccentPlace, private val mark: (AccentQueue.Item, File) -> Boolean,
                private val done: (AccentQueue.Item) -> Unit = {}, private val changed: (AccentQueue) -> Unit = {}) {
    @Volatile var q = q; private set
    /** Просили встать. */
    @Volatile var halt: AccentQueue.Stop? = null; private set
    fun stop(why: AccentQueue.Stop) { if (halt == null) halt = why }

    private class Halt(val why: AccentQueue.Stop) : Exception()

    fun run(): AccentQueue {
        try { while (true) { val i = q.next; if (i < 0) break; halt?.let { throw Halt(it) }; one(i) } }
        catch (e: Halt) { end(e.why) } catch (e: IOException) { end(AccentQueue.Stop.NO_SPACE) }   // не записалась сама очередь
        return q
    }
    private fun end(why: AccentQueue.Stop) {
        q = q.copy(stop = why, books = q.books.map { it.copy(tries = 0) })   // встали сами, а не умерли
        try { q.save(dir) } catch (e: IOException) {}
    }

    private fun one(i: Int) {
        val b = q.books[i]; val ready = File(dir, "$i.ready")
        folder { place.list() }   // нет папки - узнать до часа работы, а не после
        if (!ready.exists()) {
            if (b.tries >= TRIES) return fail(i, CLOSED to "")
            set(i) { it.copy(tries = it.tries + 1) }
            val part = File(dir, "part")
            try { if (!mark(b, part)) throw Halt(halt ?: AccentQueue.Stop.PAUSED) }
            catch (e: Halt) { part.delete(); throw e }
            catch (e: Throwable) {   // и нехватка памяти на огромной книге
                part.delete()
                if (noSpace(e)) throw Halt(AccentQueue.Stop.NO_SPACE)
                return fail(i, reason(e))
            }
            if (!part.renameTo(ready)) throw IOException("rename")
        }
        folder { put(i, ready) }
        ready.delete(); done(b)
    }
    private fun fail(i: Int, why: Pair<String, String>) = set(i) { it.copy(step = AccentQueue.Step.FAILED, why = why.first, detail = why.second) }

    private fun put(i: Int, ready: File) {
        val b = q.books[i]
        if (settle(b, ready)) return set(i) { it.copy(step = AccentQueue.Step.DONE, out = b.planned, planned = "", doc = "") }
        val name = AccentQueue.free(b.out, place.list().keys)
        set(i) { it.copy(planned = name, doc = "") }   // раньше самого файла: процесс могут убить и здесь
        if (!fill(i, name + TMP, ready) { place.rename(it, name) }) fill(i, name, ready) { true }   // папка не переименовывает: сразу под своим именем, огрызок узнает settle
        set(i) { it.copy(step = AccentQueue.Step.DONE, out = name, planned = "", doc = "") }
    }
    /** Новый файл [name] с содержимым [ready]; дальше [then] не вышло - его нет. */
    private fun fill(i: Int, name: String, ready: File, then: (String) -> Boolean): Boolean {
        val id = place.create(name); var ok = false
        try { set(i) { it.copy(doc = id) }; place.write(id, ready); ok = then(id); return ok } finally { if (!ok) runCatching { place.delete(id) } }
    }

    /** Прошлый раз умерли, пока копия ложилась в папку: true - она там уже целиком, а начатое убрано. Чужое не трогается:
     * имя могли занять и после нас. Наш - документ [AccentQueue.Item.doc], а умерли раньше, чем его записали, - пустой файл. */
    private fun settle(b: AccentQueue.Item, ready: File): Boolean {
        if (b.planned.isEmpty()) return false
        val docs = place.list()
        for (name in listOf(b.planned, b.planned + TMP)) {
            val id = docs[name] ?: continue
            val same = runCatching { ready.inputStream().use { r -> place.open(id).use { BookRecorder.copied(r, it) } } }.getOrNull()
            if (same == true && name == b.planned) return true
            if (same != null && (id == b.doc || runCatching { place.open(id).use { it.read() < 0 } }.getOrDefault(false))) place.delete(id)
        }
        return false
    }
    /** Очередь убирают: и начатую копию из папки. */
    fun tidy() { val i = q.next; if (i >= 0) runCatching { File(dir, "$i.ready").let { if (it.exists()) settle(q.books[i], it) } } }

    private fun <T> folder(work: () -> T): T = try { work() } catch (e: Exception) { throw Halt(if (noSpace(e)) AccentQueue.Stop.NO_SPACE else AccentQueue.Stop.FOLDER) }

    private fun set(i: Int, change: (AccentQueue.Item) -> AccentQueue.Item) {
        val now = q.copy(books = q.books.toMutableList().also { it[i] = change(it[i]) })
        now.save(dir); q = now; changed(now)
    }

    /** Книгу не прочесть: удалена, вынута карта, отобрали право. */
    class Unread(cause: Throwable) : Exception(cause)

    companion object {
        const val TMP = ".tmp"
        /** Столько раз процесс может умереть на одной книге. */
        const val TRIES = 3
        const val OPEN = "OPEN"; const val MANY = "MANY"; const val CLOSED = "CLOSED"; const val OTHER = "OTHER"

        /** Причина неудачи словом, которое переживет и смерть процесса, и смену языка: одно из здешних или [BookError.Reason]. */
        fun reason(e: Throwable): Pair<String, String> = when (e) {
            is Unread -> OPEN to ""
            is BookChoice -> MANY to ""
            is BookError -> e.reason.name to e.format
            is OutOfMemoryError -> BookError.Reason.TOO_BIG.name to ""
            else -> OTHER to ""
        }
        private fun noSpace(e: Throwable) = generateSequence(e) { it.cause }.any { it is BookError && it.reason == BookError.Reason.NO_SPACE || it.message?.run { contains("ENOSPC") || contains("EDQUOT") } == true }
    }
}
