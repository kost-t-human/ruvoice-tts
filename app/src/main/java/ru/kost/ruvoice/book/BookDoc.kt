package ru.kost.ruvoice.book

import ru.kost.ruvoice.text.Chess
import ru.kost.ruvoice.text.Layers

/** SCENE - смена сцены (линия, строка из звездочек): текст пустой, голос молчит, страница показывает "* * *".
 *  Новые виды только в конец: BookCache хранит порядковый номер. */
enum class ParaKind {
    TEXT, TITLE, SUBTITLE, EPIGRAPH, POEM, CITE, AUTHOR, IMAGE, SCENE;
    /** В модели текста нет, на странице вместо него картинка, заглушка или "* * *": весь абзац - одно место, para.start. */
    val stub: Boolean get() = this == IMAGE || this == SCENE
}
enum class Style { ITALIC, BOLD }
data class StyleSpan(val start: Int, val end: Int, val style: Style)
/** at: смещение в тексте абзаца сразу после метки. */
data class NoteRef(val at: Int, val id: String, val label: String)
data class Para(val kind: ParaKind, val text: String, val styles: List<StyleSpan>, val notes: List<NoteRef>, val start: Int)
/** Ссылка на картинку: fb2 - "#id" бинарника, epub - путь файла в архиве (как ключи сносок). "data:..." - прямо в тексте.
 *  key == "" - картинки нет. alt как в книге. [decorative] - украшение: на странице видно, голос и TalkBack молчат. */
data class ImageRef(val key: String, val alt: String, val decorative: Boolean = false) {
    /** alt для озвучки и подписи: пусто, если это имя файла ("image4.jpg", "C:\\рис\\моя карта.png") или "img_12", "Рисунок 3". */
    fun spokenAlt(): String {
        val a = alt.trim()
        return if ((' ' !in a || '\\' in a) && fileAltRe.matches(a) || stubAltRe.matches(a)) "" else a
    }
    private companion object {
        val fileAltRe = Regex(".+\\.(jpe?g|png|gif|webp|svg|bmp|tiff?|wmf|emf)", RegexOption.IGNORE_CASE)
        val stubAltRe = Regex("(image|img|picture|pic|cover|fig|illustration|рисунок|рис\\.?|иллюстрация|картинка|обложка|объект)[ _-]?[0-9]*", RegexOption.IGNORE_CASE)
    }
}
/** level - вложенность в оглавлении с нуля. part - продолжение длинной главы, разрезанной по MAX_CHAPTER для верстки:
 *  название то же, что у первого куска, в оглавлении, "до конца главы" и переходах по главам не участвует. */
data class Chapter(val title: String, val paras: List<Para>, val level: Int = 0, val part: Boolean = false) {
    val start: Int get() = paras.firstOrNull()?.start ?: 0
}

/** Страница бумажного издания: номер как в книге ("vi", "55") и место, с которого она идет. */
data class PrintPage(val label: String, val offset: Int)

/** Слово из словарика книги и его объяснение. */
data class Term(val word: String, val text: String)

data class BookDoc(
    val title: String, val author: String, val lang: String,
    val chapters: List<Chapter>, val notes: Map<String, List<Para>>,
    val cover: ByteArray?,
    /** Картинки IMAGE-абзацев по Para.start. */
    val images: Map<Int, ImageRef> = emptyMap(),
    /** Страницы бумажного издания по порядку в тексте; пусто - книга их не отмечает. */
    val printed: List<PrintPage> = emptyList(),
    /** Словарик книги; пусто - его в ней нет. Сам раздел остается и в тексте. */
    val glossary: List<Term> = emptyList(),
) {
    /** [chess] из кэша; null - посчитать. */
    internal var chessKnown: Boolean? = null
    /** Прочлась не вся: файл обрезан или оборвался разбор ([BookCache] это помнит). */
    internal var torn = false
    /** Сквозная длина: сумма (text.length + 1) по всем абзацам глав. */
    val length: Int by lazy { chapters.sumOf { c -> c.paras.sumOf { it.text.length + 1 } } }

    /** Книга с партиями: ходы читаются словами ([Chess]). Считается один раз, при открытии ([ru.kost.ruvoice.player.BookFiles.load]). */
    val chess: Boolean by lazy { chessKnown ?: (Layers.of(lang) === Layers.RU && Chess.isBook(chapters.asSequence().flatMap { it.paras }.map { it.text })) }

    /** Места картинок по порядку в тексте, без украшений: по ним картинки считают и листают. */
    val pictures: List<Int> by lazy { images.filterValues { it.key.isNotEmpty() && !it.decorative }.keys.sorted() }

    private val index: List<Pair<Int, Int>> by lazy { chapters.flatMapIndexed { ci, c -> c.paras.indices.map { ci to it } } }

    /** Главы для человека: без кусков длинных глав. Продолжение читается сразу за своей главой, переход между ними не виден. */
    val toc: List<Chapter> by lazy { chapters.filter { !it.part } }
    private val starts: List<Int> by lazy { toc.filter { it.paras.isNotEmpty() }.map { it.start } }
    /** Начало главы, в которой [offset]. */
    fun chapterStart(offset: Int): Int = starts.lastOrNull { it <= offset } ?: 0
    /** Начало следующей главы, оно же конец текущей; null - глава последняя. */
    fun nextChapterStart(offset: Int): Int? = starts.firstOrNull { it > offset }

    /** (глава, абзац) по сквозному смещению: последний абзац с start <= offset. */
    fun paraAt(offset: Int): Pair<Int, Int> {
        if (index.isEmpty()) return 0 to 0
        var lo = 0; var hi = index.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            val (c, p) = index[mid]
            if (chapters[c].paras[p].start <= offset) lo = mid else hi = mid - 1
        }
        return index[lo]
    }

    override fun equals(other: Any?) = other is BookDoc && title == other.title && author == other.author && lang == other.lang &&
        chapters == other.chapters && notes == other.notes && images == other.images && printed == other.printed && glossary == other.glossary && (cover contentEquals other.cover)
    override fun hashCode() = listOf(title, author, lang, chapters, notes, images, printed, glossary, cover?.contentHashCode()).hashCode()
}
