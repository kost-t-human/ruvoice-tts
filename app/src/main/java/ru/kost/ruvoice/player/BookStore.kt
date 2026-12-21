package ru.kost.ruvoice.player

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

data class AwakeMark(val offset: Int, val at: Long)
/** Правка "в этом абзаце": символы [from, to) абзаца, начинающегося с paraStart, читаются как replacement. */
data class ParaEdit(val paraStart: Int, val from: Int, val to: Int, val replacement: String)
data class BookEntry(
    val uri: String, val title: String, val author: String, val position: Int, val openedAt: Long,
    val marks: List<AwakeMark>, val slept: IntRange?, val stoppedByTimer: Boolean, val edits: List<ParaEdit>,
)

/** Последние книги одним json-файлом; запись атомарна (tmp + rename), битый файл читается как пустой. */
class BookStore(private val file: File) {
    fun all(): List<BookEntry> = load().sortedByDescending { it.openedAt }
    fun get(uri: String): BookEntry? = load().firstOrNull { it.uri == uri }
    fun put(e: BookEntry) = save(load().filter { it.uri != e.uri } + e)
    fun remove(uri: String) = save(load().filter { it.uri != uri })

    private fun load(): List<BookEntry> = try {
        val a = JSONArray(file.readText(Charsets.UTF_8))
        List(a.length()) { a.getJSONObject(it).let(::fromJson) }
    } catch (e: Exception) { emptyList() }

    private fun save(list: List<BookEntry>) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        try {
            tmp.writeText(JSONArray(list.map(::toJson)).toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) throw IOException("rename ${tmp.path}")
        } catch (e: Exception) { tmp.delete(); throw e }
    }

    private fun toJson(e: BookEntry) = JSONObject()
        .put("uri", e.uri).put("title", e.title).put("author", e.author).put("position", e.position)
        .put("openedAt", e.openedAt).put("stoppedByTimer", e.stoppedByTimer)
        .put("marks", JSONArray(e.marks.map { JSONArray().put(it.offset).put(it.at) }))
        .put("slept", e.slept?.let { JSONArray().put(it.first).put(it.last) } ?: JSONObject.NULL)
        .put("edits", JSONArray(e.edits.map { JSONArray().put(it.paraStart).put(it.from).put(it.to).put(it.replacement) }))

    private fun fromJson(o: JSONObject) = BookEntry(
        o.getString("uri"), o.getString("title"), o.getString("author"), o.getInt("position"), o.getLong("openedAt"),
        o.getJSONArray("marks").let { a -> List(a.length()) { AwakeMark(a.getJSONArray(it).getInt(0), a.getJSONArray(it).getLong(1)) } },
        o.optJSONArray("slept")?.let { it.getInt(0)..it.getInt(1) },
        o.getBoolean("stoppedByTimer"),
        o.getJSONArray("edits").let { a ->
            List(a.length()) { a.getJSONArray(it).let { r -> ParaEdit(r.getInt(0), r.getInt(1), r.getInt(2), r.getString(3)) } }
        },
    )
}
