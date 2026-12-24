package ru.kost.ruvoice.player

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import ru.kost.ruvoice.Dicts
import ru.kost.ruvoice.text.Replacements
import java.io.File

/** Правки, которые ходят между телефонами: [set] - что действует, [at] - когда менял человек. Время есть, а правки нет - ее тогда сняли:
 * без этого ее вернул бы файл другого телефона. Правка без времени сделана в прежней версии и уступает любой со временем. */
data class Fixes<K, V>(val set: Map<K, V>, val at: Map<K, Long> = emptyMap()) {
    /** Человек сменил правки на [new]. */
    fun changed(new: Map<K, V>, now: Long): Fixes<K, V> =
        // не раньше прежнего: у телефона, чьи часы отстают, новая правка иначе проиграла бы той, которую сменила
        Fixes(new, at + (set.keys + new.keys).filter { set[it] != new[it] }.associateWith { maxOf(now, time(it) + 1) }).fresh(now)

    /** С правками другого телефона: из двух - поздняя, поровну - здешняя. [byHand] - файл загрузил человек: снятое в нем действует снова. */
    fun merge(there: Fixes<K, V>, now: Long, byHand: Boolean = false): Fixes<K, V> {
        val set = LinkedHashMap(set); val at = LinkedHashMap(at)
        for (k in there.set.keys + there.at.keys) {
            val v = there.set[k]; val t = there.time(k); val known = k in set || k in at
            if (known && t <= time(k)) { if (byHand && v != null && k !in set) { set[k] = v; at[k] = maxOf(now, time(k) + 1) } }   // позже, чем сняли, чьи бы часы ни спешили
            else if (byHand && v == null && k in set) at[k] = maxOf(now, t + 1)
            else { if (v == null) set.remove(k) else set[k] = v; if (t > 0) at[k] = t }
        }
        return Fixes(set, at).fresh(now)
    }

    fun time(k: K): Long = at[k] ?: 0
    companion object {
        /** Время из файла берется как есть, и из будущего тоже: обрезанное по здешним часам менялось бы при каждом чтении, и правка с телефона,
         * чьи часы спешат, снова и снова становилась бы позже здешней. Предел только от битого файла. */
        const val MAX = 4_102_444_800_000   // 2100 год
        fun time(t: Long): Long = t.coerceIn(0, MAX)
    }
    /** Снятое помнится столько же, сколько снятые закладки. */
    private fun fresh(now: Long) = if (at.all { (k, t) -> k in set || now - t < PlayerRules.GONE_MS }) this else copy(at = at.filter { (k, t) -> k in set || now - t < PlayerRules.GONE_MS })
}

/** Свои строки словарей для общей папки ([PlacesFolder]): списки, куда пишет окно "Как читать", целиком. Менял ли их человек, видно
 * по разнице с тем, что было в прошлый обмен ([Kept]): строки правят и окно, и вкладка словарей, и "Проверка". */
object OwnLines {
    /** Список больше - загруженный словарь, а не правки: файл мест с ним прежние версии уже не прочли бы. Остается на телефоне. */
    private const val MAX_BYTES = 300_000L
    private const val MAX_LINE = 500
    private const val MAX_LINES = 40_000

    /** [lists] - откуда строки: выбранный для правок список могли сменить. [fixes] - ключ строки и она сама. */
    private class Kept(val lists: Set<String>, val fixes: Fixes<String, String>)
    /** Рядом со списками, но не список: в файл настроек не идет, а с облачной копией уходит вместе с ними. */
    private fun file(root: File, kind: Dicts.Kind) = File(Dicts.dir(root, kind), "Общая папка.sync")
    private fun kept(root: File, kind: Dicts.Kind): Kept? = try {
        JSONObject(file(root, kind).readText()).let { o -> Kept(o.getJSONArray("lists").let { a -> List(a.length(), a::getString) }.toSet(), parse(kind, o.getJSONArray("lines"))) }
    } catch (e: Exception) { null }
    private fun keep(root: File, kind: Dicts.Kind, k: Kept) =
        Dicts.writeIfChanged(file(root, kind), JSONObject().put("lists", JSONArray(k.lists)).put("lines", json(k.fixes)).toString())

    /** Выключенная строка - та же правка, только выключенная. */
    private fun key(kind: Dicts.Kind, line: String): String? = Dicts.key(kind, line.removePrefix(Dicts.OFF))?.let { if (kind == Dicts.Kind.REPLACE) Replacements.sameKey(it) else it }

    fun json(f: Fixes<String, String>) = JSONArray(f.set.map { (k, l) -> JSONArray().put(f.time(k)).put(l) } + f.at.filterKeys { it !in f.set }.map { (k, t) -> JSONArray().put(t).put("").put(k) })
    /** Битое и лишнее пропускается: строка из чужого файла ложится в словарь как есть. */
    fun parse(kind: Dicts.Kind, a: JSONArray?): Fixes<String, String> {
        val set = LinkedHashMap<String, String>(); val at = HashMap<String, Long>()
        for (i in 0 until minOf(a?.length() ?: 0, MAX_LINES)) try {
            val r = a!!.getJSONArray(i); val t = Fixes.time(r.getLong(0)); val l = r.getString(1).trim()
            if (l.length > MAX_LINE || l.any { it == '\n' || it == '\r' }) continue
            val k = if (l.isEmpty()) r.getString(2) else key(kind, l) ?: continue
            if (l.isNotEmpty()) set[k] = l
            if (t > 0) at[k] = t
        } catch (e: JSONException) { }
        return Fixes(set, at)
    }

    /** Что в списках сейчас, вместе с [there] с другого телефона; новое ложится в список [into], [on] - включен ли список. true - списки от этого сменились. */
    fun sync(root: File, kind: Dicts.Kind, into: String, there: Fixes<String, String>? = null, on: (String) -> Boolean = { true }, now: Long = System.currentTimeMillis()): Pair<Fixes<String, String>, Boolean> = synchronized(Dicts.writing) {
        val old = kept(root, kind); val lists = old?.lists.orEmpty() + into
        fun shared(n: String) = n == into || n in lists && on(n)   // строки выключенного списка здесь не действуют, и другим телефонам они ни к чему
        val own = Dicts.files(root, kind).filter { !Dicts.isSystem(Dicts.name(it)) }
        val texts = own.filter { shared(Dicts.name(it)) && it.length() <= MAX_BYTES }.associateWith { it.readText().split('\n') }
        val set = LinkedHashMap<String, String>(); val long = HashSet<String>()
        for (raw in texts.values.flatten()) {
            val l = raw.trim(); val k = key(kind, l) ?: continue
            if (l.length > MAX_LINE) long += k
            else if (!(l.startsWith(Dicts.OFF) && set[k]?.startsWith(Dicts.OFF) == false)) set[k] = l
        }
        // список переименовали, выключили или он вырос больше предела: строка на месте, значит, ее не убирали
        val lost = old?.fixes?.set.orEmpty().filterKeys { it !in set }; val lines = lost.entries.associate { (k, l) -> l to k }
        if (lost.isNotEmpty()) for (f in own - texts.keys) {
            // в выросшем слово могли и поправить: новое чтение отсюда не уходит, но и прежнее не удалено
            val grown = Dicts.name(f) in lists
            if (!grown && !on(Dicts.name(f))) continue   // копия до чистки: строку убрали, хоть она там и осталась
            f.forEachLine { raw -> val l = raw.trim(); (lines[l] ?: if (grown) key(kind, l) else null)?.let { k -> lost[k]?.let { set[k] = it } } }
        }
        for (k in long) lost[k]?.let { if (k !in set) set[k] = it }   // то же со строкой, которая стала слишком длинной
        // удаленный список времени не хранит
        val time = if (old != null && old.lists.any { n -> own.none { Dicts.name(it) == n } }) now else texts.keys.maxOfOrNull { it.lastModified() }?.coerceAtMost(now) ?: now
        val mine = old?.fixes?.changed(set, time) ?: Fixes(set)
        val got = if (there == null) mine else mine.merge(there, now)
        val moved = (set.keys + got.set.keys).filterTo(HashSet()) { set[it] != got.set[it] }
        if (moved.isNotEmpty()) write(root, kind, into, own, texts, moved, set, got.set, on)
        keep(root, kind, Kept(lists.filterTo(HashSet()) { Dicts.file(root, kind, it).exists() }, got))
        got to moved.isNotEmpty()
    }

    /** Строки [moved] в списках: были [was], стали [new]. Место прежнее, новых - в конце [into]. */
    private fun write(root: File, kind: Dicts.Kind, into: String, own: List<File>, texts: Map<File, List<String>>, moved: Set<String>, was: Map<String, String>, new: Map<String, String>, on: (String) -> Boolean) {
        val met = HashSet<String>(); val laid = HashSet<String>()
        for (f in texts.keys + (own - texts.keys)) {
            val mine = f in texts; val live = mine || on(Dicts.name(f))   // строка в выключенном списке не действует: нужна и в [into]
            if (!mine && moved.all { it in met || it !in was }) break
            val lines = texts[f] ?: f.readText().split('\n'); var changed = false
            val out = lines.mapNotNull { raw ->
                val l = raw.trim(); val k = key(kind, l)
                // в чужом для правок списке трогаем только саму эту строку: на то же слово там бывает и другая
                if (k == null || k !in moved || !mine && (l != was[k])) raw else { changed = true; met += k; new[k]?.takeIf { live && laid.add(k) || !live } }
            }
            if (changed) Dicts.replace(f, out.joinToString("\n"))
        }
        val add = new.filterKeys { it in moved && it !in laid }.values
        if (add.isEmpty()) return
        val f = Dicts.file(root, kind, into); val text = if (f.exists()) f.readText() else ""
        f.parentFile!!.mkdirs()
        Dicts.replace(f, text + (if (text.isEmpty() || text.endsWith("\n")) "" else "\n") + add.joinToString("") { it + "\n" })
    }

    /** Список переименовали: правки ушли вместе с ним. */
    fun renamed(root: File, kind: Dicts.Kind, from: String, to: String): Unit = synchronized(Dicts.writing) {
        kept(root, kind)?.takeIf { from in it.lists }?.let { keep(root, kind, Kept(it.lists - from + to, it.fixes)) }
    }
    /** Списки заменили из файла настроек: чего в нем нет, того человек не убирал, и с других телефонов это не снимать. А снятое раньше,
     * но вернувшееся с файлом, при обмене станет поздним, как любая правка. */
    fun forget(root: File): Unit = synchronized(Dicts.writing) {
        for (kind in Dicts.Kind.values()) kept(root, kind)?.let { old ->
            val now = Dicts.files(root, kind).filter { Dicts.name(it) in old.lists }.flatMapTo(HashSet()) { f -> f.readLines().mapNotNull { key(kind, it.trim()) } }
            val lost = old.fixes.set.keys - now
            keep(root, kind, Kept(old.lists, Fixes(old.fixes.set - lost, old.fixes.at - lost)))
        }
    }
}
