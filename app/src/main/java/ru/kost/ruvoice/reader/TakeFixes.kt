package ru.kost.ruvoice.reader

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.util.Log
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.book.Para
import ru.kost.ruvoice.book.ParaKind
import ru.kost.ruvoice.library.LibBook
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.OwnText
import ru.kost.ruvoice.player.ParaEdit
import ru.kost.ruvoice.player.PlayerRules
import ru.kost.ruvoice.player.PlayerService
import java.util.concurrent.Executors

/** Правка на всю книгу из другой книги; [n] - в скольких местах этой она сработает. */
class TakePick(val edit: ParaEdit, val n: Int)
/** Книга [book] и те ее правки, чьи слова есть в открытой, частые сверху. */
class TakeFrom(val book: BookEntry, val picks: List<TakePick>)
/** Что взять в книгу [doc], у которой свои правки были [own]. [series] - ближайший прошлый том серии, где есть что взять, он же в
 * [from]; [offered] - о нем уже сказали. */
class Takes(val doc: BookDoc, val uri: String, val own: List<ParaEdit>, val from: List<TakeFrom>, val series: TakeFrom?, val offered: Boolean)

/** Правки из прошлого тома или другой книги: решения без Android. */
object TakeRules {
    /** Что нашлось в книгах [all] для [uri]; [file] - файл библиотеки по uri. null - велели бросить. */
    fun find(all: List<BookEntry>, uri: String, doc: BookDoc, books: () -> List<LibBook>, file: (String) -> String?, stop: () -> Boolean = { false }): Takes? {
        val here = all.firstOrNull { it.uri == uri }; val own = here?.edits.orEmpty()
        // свой текст правок на всю книгу не хранит: их слова выдали бы, что в нем написано
        val from = if (OwnText.mine(uri)) emptyList() else all.filter { it.uri != uri && !OwnText.mine(it.uri) }.map { it to fresh(own, it.edits) }.filter { it.second.isNotEmpty() }
        val n = count(doc.chapters.asSequence().flatMap { it.paras }, own, from.flatMapTo(HashSet()) { (_, l) -> l.map { it.word } }, stop) ?: return null
        val got = from.map { (e, l) -> TakeFrom(e, l.mapNotNull { x -> n[x.word]?.let { TakePick(x, it) } }.sortedByDescending { it.n }) }.filter { it.picks.isNotEmpty() }
        val lib = if (got.isEmpty()) emptyList() else books(); val f = if (lib.isEmpty()) null else file(uri)
        val before = lib.firstOrNull { it.file == f }?.let { PlayerRules.beforeInSeries(it, lib) }.orEmpty()
        return Takes(doc, uri, own, got, before.firstNotNullOfOrNull { b -> got.firstOrNull { file(it.book.uri) == b.file } }, here?.offered != false)
    }

    /** Правки на всю книгу из [other], которых нет среди своих [own]: свое чтение слова не меняется. */
    fun fresh(own: List<ParaEdit>, other: List<ParaEdit>): List<ParaEdit> {
        val mine = own.filter { it.whole }.mapTo(HashSet()) { it.word }
        return other.filter { it.whole && it.word !in mine }.distinctBy { it.word }
    }

    /** В скольких местах сработала бы правка каждого из [words]; не встретилось - ее нет. Нет и фразы, которая заглушила бы свою правку
     * слова из нее. */
    private fun count(paras: Sequence<Para>, own: List<ParaEdit>, words: Set<String>, stop: () -> Boolean): Map<String, Int>? {
        val out = HashMap<String, Int>(); val no = HashSet<String>()
        if (words.isEmpty()) return out
        val keys = words.map { ParaEdit(ParaEdit.BOOK, 0, 0, "", it) to Pronounce.words(it) }
        for (p in paras) {
            if (stop()) return null
            if (p.kind == ParaKind.IMAGE || p.text.isEmpty()) continue
            val here = Pronounce.words(p.text)
            val met = keys.filter { (e, k) -> here.containsAll(k) && e.word !in no }
            if (met.isEmpty()) continue
            val mine = Pronounce.at(p, own)
            for ((e, _) in met) {
                val all = Pronounce.at(p, own + e)
                if (!all.containsAll(mine)) no += e.word else if (all.size > mine.size) out[e.word] = (out[e.word] ?: 0) + all.size - mine.size   // merge - с Android 7
            }
        }
        return out - no
    }
}

/** Ищет [TakeRules.find] на потоке низкого приоритета: книгу целиком, поэтому только если в других книгах правки есть. Главный поток. */
class TakeScan(ctx: Context, private val ready: (Takes) -> Unit) {
    private val app = ctx.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "take-fixes") }
    /** Номер вопроса: прежний бросает работу. */
    @Volatile private var id = 0

    fun of(doc: BookDoc, uri: String, then: () -> Unit = {}) {
        val me = ++id
        io.execute {
            val r = runCatching { TakeRules.find(PlayerService.store(app).all(), uri, doc, { Library.now(app).books }, Library::file) { id != me } }
                .onFailure { Log.w("RuVoice", "правки других книг: ${it.javaClass.simpleName}") }.getOrNull()   // в сообщении бывает текст книги
            main.post { if (id == me && r != null) { ready(r); then() } }
        }
    }
    fun close() { id++; io.shutdown() }
}
