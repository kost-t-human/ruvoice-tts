package ru.kost.ruvoice

import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Работа [work] на потоке [io], итог [done] - на главном: когда готово ([post]) или раньше, если его там дождались ([now]). */
internal class Later<T>(io: ExecutorService, post: (Runnable) -> Unit, work: () -> T, private val done: (Result<T>) -> Unit) {
    private val job = io.submit(Callable { runCatching(work) })
    private var over = false

    init { io.execute { post { now() } } }

    /** Дождаться и отдать итог; с [ms] - не дольше, false - не успело, итог придет сам. */
    fun now(ms: Long = Long.MAX_VALUE): Boolean {
        if (over) return true
        val r = try { job.get(ms, TimeUnit.MILLISECONDS) } catch (e: TimeoutException) { return false }
        over = true; done(r)
        return true
    }
    /** Итог не нужен; не начатое и не начнется. */
    fun drop() { over = true; job.cancel(false) }

    companion object {
        private fun one(name: String) = Executors.newSingleThreadExecutor { Thread(it, name) }
        /** Чтение и запись списков, одна очередь на процесс: прочтут то, что записали до этого. */
        val IO = one("dict-io")
        val FIND = one("dict-find")
    }
}

/** Строки списка на вкладке, их разбор и порядок показа. Не меняется: правка дает новый, а прежний дочитывают запись и поиск в фоне. */
internal class DictRows private constructor(private val how: How, val lines: List<String>, val parsed: List<Any?>, private val sorted: IntArray) {
    /** Разбор строки (null - комментарий, пустая или битая) и слово, по которому она стоит в алфавите; [name] null - как в файле. */
    class How(val parse: (String) -> Any?, val name: ((Any) -> String)?)

    /** Номера записей в порядке показа. */
    val order: List<Int> = sorted.asList()

    /** Где теперь строка, которая была [line] на месте [i]; -1 - нигде. */
    fun at(i: Int, line: String) = if (lines.getOrNull(i) == line) i else lines.indexOf(line)

    fun remove(i: Int): DictRows {
        val o = IntArray(sorted.size - if (parsed[i] == null) 0 else 1); var n = 0
        for (x in sorted) if (x != i) o[n++] = if (x > i) x - 1 else x
        return DictRows(how, ArrayList(lines).apply { removeAt(i) }, ArrayList(parsed).apply { removeAt(i) }, o)
    }

    fun insert(i: Int, line: String): DictRows {
        val p = how.parse(line); val o = IntArray(sorted.size + if (p == null) 0 else 1)
        for (k in sorted.indices) o[k] = sorted[k].let { if (it >= i) it + 1 else it }
        val all = ArrayList(parsed).apply { add(i, p) }
        if (p != null) {
            val name = how.name; val c = Dicts.COLLATOR; val own = name?.invoke(p)
            var lo = 0; var hi = sorted.size   // одинаковые слова стоят как в файле, так же их ставит of
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                val d = (if (own == null) 0 else c.compare(name(all[o[mid]]!!), own)).let { if (it == 0) o[mid].compareTo(i) else it }
                if (d < 0) lo = mid + 1 else hi = mid
            }
            o.copyInto(o, lo + 1, lo, sorted.size); o[lo] = i
        }
        return DictRows(how, ArrayList(lines).apply { add(i, line) }, all, o)
    }

    fun set(i: Int, line: String) = remove(i).insert(i, line)

    companion object {
        fun of(how: How, lines: List<String>): DictRows {
            val parsed = lines.map(how.parse); val own = lines.indices.filter { parsed[it] != null }; val name = how.name
            return DictRows(how, lines, parsed, (if (name == null) own else Dicts.sorted(own) { name(parsed[it]!!) }).toIntArray())
        }
    }
}

/** Файл списка, каким его прочли. [own] false - пишет его не вкладка (системный, см. DictListFragment.moved), и правки в нем не проверяются. */
private class DictFile(val file: File, private val own: Boolean) {
    private var stamp = ""
    private fun disk() = "${file.path}|${file.lastModified()}|${file.length()}"

    // отметка - того, что прочли: разбор идет долго, файл за это время могли изменить
    fun read(): List<String> = synchronized(Dicts.writing) { stamp = disk(); if (file.exists()) file.readLines() else emptyList() }
    fun fresh() = synchronized(Dicts.writing) { disk() == stamp }
    fun accept() = synchronized(Dicts.writing) { stamp = disk() }
    /** false - файл с тех пор изменили не отсюда: чужое не затерто. */
    fun write(lines: List<String>): Boolean = synchronized(Dicts.writing) {
        if (own) { if (disk() != stamp) return false; Dicts.replace(file, lines.joinToString("\n")) }
        stamp = disk()
        true
    }
    fun intact() = !own || fresh()
}

/**
 * Список, открытый на вкладке. Читается и разбирается в фоне ([open]), правка видна сразу ([edit]), пишется в фоне по очереди ([commit]).
 * Правка не пропадает: [persist] дожидается записи и повторяет неудавшуюся, а изменили файл в другом окне - не пишется ни одна из правок
 * прежнего чтения, и каждая об этом узнает. Все зовется с главного потока.
 */
internal class DictSheet(private val how: DictRows.How, private val post: (Runnable) -> Unit, private val io: ExecutorService = Later.IO) {
    enum class End { OK, CHANGED, FAILED }

    var rows = DictRows.of(how, emptyList()); private set
    /** Строки, которые точно на диске; те же, что в [rows], - писать нечего. */
    private var saved = rows.lines
    private var disk: DictFile? = null
    private var load: Later<*>? = null
    private val writes = ArrayList<Later<*>>()
    val loading get() = load != null

    /** Прочесть [file]. Тот же список до [done] остается прежним, вместо другого - пусто. [done] получает ошибку, если не прочлось. */
    fun open(file: File, own: Boolean, done: (Throwable?) -> Unit) {
        // не записалось и теперь - прочесть можно только прежнее, без правки: остается то, что на экране
        if (persist() == End.FAILED && disk?.file == file) return done(null)
        load?.drop()
        val d = DictFile(file, own)
        if (disk?.file != file) { disk = d; rows = DictRows.of(how, emptyList()); saved = rows.lines }
        load = Later(io, post, { DictRows.of(how, d.read()) }) { r ->
            load = null
            r.onSuccess { disk = d; rows = it; saved = it.lines }
            done(r.exceptionOrNull())
        }
    }
    /** Дождаться чтения, [ms] - не дольше. Правке нужны строки, какие они сейчас. */
    fun loaded(ms: Long = Long.MAX_VALUE): Boolean { while (true) if (!(load ?: return true).now(ms)) return false }

    /** Файл тот же, что прочли и писали отсюда. */
    fun fresh(file: File) = disk?.let { it.file == file && it.fresh() } == true
    /** Файл пересобрали, как и просили правкой: [rows] уже такие. */
    fun accept() { disk?.accept() }

    fun edit(change: DictRows.() -> DictRows) { rows = rows.change() }

    /** Записать [rows], какие они сейчас; [done] - когда записано, не вышло или нельзя. */
    fun commit(done: (End) -> Unit) {
        val d = disk ?: return; val lines = rows.lines; lateinit var w: Later<*>
        w = Later(io, post, { d.write(lines) }) { r ->
            writes.remove(w)
            val end = end(r); if (end == End.OK && disk === d) saved = lines
            done(end)
        }
        writes += w; w.now(SOON)
    }
    /** Все правки на диске или известно, почему нет. */
    fun persist(): End {
        while (writes.isNotEmpty()) writes[0].now()
        return if (load != null) End.OK else if (rows.lines !== saved) write() else if (disk?.intact() != false) End.OK else End.CHANGED
    }
    private fun write(): End { val lines = rows.lines; return end(runCatching { disk!!.write(lines) }).also { if (it == End.OK) saved = lines } }
    private fun end(r: Result<Boolean>) = r.fold({ if (it) End.OK else End.CHANGED }, { End.FAILED })

    companion object {
        /** Столько главный поток ждет сам, мс: обычный список успевает, и на экране все меняется разом. */
        const val SOON = 50L
        const val SOON_LOAD = 150L
    }
}
