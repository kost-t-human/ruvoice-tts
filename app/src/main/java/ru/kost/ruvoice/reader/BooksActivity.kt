package ru.kost.ruvoice.reader

import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.annotation.VisibleForTesting
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import ru.kost.ruvoice.R
import ru.kost.ruvoice.SettingsActivity
import ru.kost.ruvoice.UserError
import ru.kost.ruvoice.action
import ru.kost.ruvoice.clearActions
import ru.kost.ruvoice.clickLabel
import ru.kost.ruvoice.errorText
import ru.kost.ruvoice.library.Library
import ru.kost.ruvoice.player.BookEntry
import ru.kost.ruvoice.player.BooksFile
import ru.kost.ruvoice.player.OwnText
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.snack
import ru.kost.ruvoice.stackIfTight
import ru.kost.ruvoice.uiLocale
import java.io.File
import java.util.Date
import java.util.concurrent.Executors

/** "RuVoice Книги": последние книги и открытие файла, вторая вкладка - библиотека ([LibraryPane]). Книга, до которой больше не дотянуться, остается в списке со своим
 * местом: файл можно выбрать снова, убирает ее только человек. */
class BooksActivity : AppCompatActivity() {
    private class Row(val book: BookEntry, val lost: Boolean)

    private var rows = emptyList<Row>()
    private val adapter = Adapter()
    private val trouble by lazy { TroubleRow(findViewById(R.id.trouble)) }
    private val now by lazy { NowReading(findViewById(R.id.nowReading)) }
    /** Файл потерянной книги выбирают тем же путем: место к новому uri переносит плеер, узнав книгу по содержимому. */
    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) ReaderActivity.open(this, it) }
    /** Файлов можно выбрать несколько, они читаются подряд. */
    private val many = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { if (it.isNotEmpty()) ReaderActivity.open(this, it) }

    /** Только память телефона и карта: в облачной папке каждое название пришлось бы скачивать. */
    private val folder: ActivityResultLauncher<Uri?> = registerForActivityResult(PickFolder(local = true)) { if (it != null) library.added(it) }
    @VisibleForTesting internal val library by lazy { LibraryPane(this, io, { choose { folder.launch(null) } }) { count(1, R.string.library_tab, it) } }
    private val tabs by lazy { findViewById<TabLayout>(R.id.tabs) }

    private val saver = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { if (it != null) savePlaces(it) }
    private val loader = registerForActivityResult(ActivityResultContracts.OpenDocument()) { if (it != null) readPlaces(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_books)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.root)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        // система по "Назад" только прячет экран со значка, и значок показал бы снова список. Раньше library: там свой "Назад" по папкам
        onBackPressedDispatcher.addCallback(this) { finish() }
        findViewById<RecyclerView>(R.id.books).let { it.layoutManager = LinearLayoutManager(this); it.adapter = adapter }
        findViewById<LinearLayout>(R.id.buttons).stackIfTight()
        findViewById<View>(R.id.open).setOnClickListener { choose { many.launch(arrayOf("*/*")) } }
        val refresh: MenuItem
        findViewById<MaterialToolbar>(R.id.toolbar).menu.run {
            refresh = add(R.string.library_refresh).setVisible(false).setOnMenuItemClickListener { library.refresh(); true }
            add(R.string.library_folders).setOnMenuItemClickListener { tabs.selectTab(tabs.getTabAt(1)); library.folders(); true }
            add(R.string.books_save).setOnMenuItemClickListener { askSave(); true }
            add(R.string.books_load).setOnMenuItemClickListener { choose { loader.launch(arrayOf("application/json", "text/*", "*/*")) }; true }
        }
        findViewById<View>(R.id.paste).setOnClickListener { paste() }
        fun tab(i: Int) { findViewById<View>(R.id.recent).visibility = if (i == 0) View.VISIBLE else View.GONE; refresh.isVisible = i == 1; library.show(i == 1) }
        tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(t: TabLayout.Tab) = tab(t.position)
            override fun onTabUnselected(t: TabLayout.Tab) {}
            override fun onTabReselected(t: TabLayout.Tab) {}
        })
        savedInstanceState?.let { library.restore(it); tabs.selectTab(tabs.getTabAt(it.getInt(TAB))) }
        if (savedInstanceState == null) { onIntent(intent); if (intent.component?.className == ICON) toLast() }
    }

    /** Открыли значком: сразу последняя книга, список под ней по "Назад". */
    private fun toLast() {
        val app = applicationContext
        io.execute {
            val e = PlayerService.store(app).last(); val granted = granted(app)
            if (BookRules.resumes(e) { lost(it, granted) }) runOnUiThread { if (!isFinishing && !isDestroyed) ReaderActivity.open(this, Uri.parse(e!!.uri)) }
        }
    }

    private fun granted(ctx: Context) = ctx.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri.toString() }.toSet()
    private fun lost(uri: String, granted: Set<String>) = BookRules.lost(uri, granted) { File(it).exists() }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); onIntent(intent) }
    private fun onIntent(i: Intent) {
        if (i.getBooleanExtra(PICK, false)) { i.removeExtra(PICK); pick() }
        if (i.getBooleanExtra(LINK, false)) { i.removeExtra(LINK); linkOnly() }
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putInt(TAB, tabs.selectedTabPosition); library.save(outState) }

    override fun onStart() { super.onStart(); now.start(); trouble.run { check(); show(null) }; load(); library.start() }
    override fun onStop() { library.stop(); now.stop(); super.onStop() }

    /** Чтецу вкладка [i] называется с числом книг. */
    private fun count(i: Int, name: Int, n: Int) {
        val say = getString(R.string.library_tab_count, getString(name), resources.getQuantityString(R.plurals.library_books, n, n))
        tabs.getTabAt(i)?.run { if (contentDescription != say) contentDescription = say }
    }

    private fun load() {
        val app = applicationContext
        io.execute {
            val granted = granted(app)
            val list = PlayerService.store(app).all().map { Row(it, lost(it.uri, granted)) }
            val read = list.mapNotNull { r -> val e = r.book
                val n = if (BookRules.finished(e)) 100 else BookRules.percent(e)?.takeIf { it > 0 }
                n?.let { Library.file(e.uri) }?.let { it to n } }.toMap()
            runOnUiThread { show(list); library.progress = read }
        }
    }

    private fun show(list: List<Row>) {
        rows = list
        adapter.notifyDataSetChanged()
        count(0, R.string.library_recent, list.size)
        findViewById<View>(R.id.empty).visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun pick() = choose { picker.launch(arrayOf("*/*")) }
    private fun choose(start: () -> Unit) { try { start() } catch (e: ActivityNotFoundException) { snack(getString(R.string.books_no_picker)) } }
    private fun snack(text: String) { snack(findViewById(R.id.root), text) }

    // --- файл мест и закладок для другого телефона ---

    private fun askSave() {
        MaterialAlertDialogBuilder(this).setMessage(R.string.books_save_ask)
            .setPositiveButton(R.string.save) { _, _ -> choose { saver.launch("ruvoice-books.json") } }
            .setNegativeButton(R.string.cancel, null).show()
    }

    /** Работа с файлом не на главном потоке; [then] - на главном, если экран еще открыт. */
    private fun <T> disk(work: () -> T, then: (T) -> Unit) = io.execute {
        val r = runCatching(work)
        runOnUiThread { if (!isDestroyed) r.fold(then) { snack(errorText(it)) } }
    }

    private fun savePlaces(uri: Uri) = disk({
        val file = BooksFile.build(applicationContext)
        contentResolver.openOutputStream(uri, "wt")?.use { it.write(file) } ?: throw UserError("файл не открылся", R.string.err_write_file)
    }) { snack(getString(R.string.books_saved)) }

    private fun readPlaces(uri: Uri) = disk({
        contentResolver.openInputStream(uri)?.use { BooksFile.read(it) } ?: throw UserError("файл не открылся", R.string.err_open_file)
    }, ::askLoad)

    private fun askLoad(f: BooksFile) {
        val pad = (20 * resources.displayMetrics.density).toInt()
        val prefs = MaterialCheckBox(this).apply { setText(R.string.books_load_prefs); isChecked = true }
        MaterialAlertDialogBuilder(this).setTitle(R.string.books_load).setMessage(getString(R.string.books_load_ask, f.books.size))
            .apply { if (f.hasPrefs) setView(FrameLayout(context).apply { setPadding(pad, 0, pad, 0); addView(prefs) }) }
            .setPositiveButton(R.string.books_load_yes) { _, _ ->
                PlayerService.merge(this, f, f.hasPrefs && prefs.isChecked) { r ->
                    if (!isDestroyed) { load(); snack(r.fold({ getString(R.string.books_loaded, it) }, { errorText(it) })) }
                }
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    /** Буфер читается только по нажатию: система показывает человеку, кто в него заглянул. */
    private fun paste() {
        val clip = getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.let { c -> (0 until c.itemCount).mapNotNull { c.getItemAt(it).text }.joinToString("\n") }.orEmpty()
        when (OwnText.prepare(text)) {
            null -> linkOnly()
            "" -> snack(getString(R.string.books_no_text))
            else -> ReaderActivity.paste(this, text)
        }
    }

    private fun linkOnly() { MaterialAlertDialogBuilder(this).setMessage(R.string.books_link_only).setPositiveButton(R.string.close, null).show() }

    private fun askRemove(r: Row) {
        MaterialAlertDialogBuilder(this)
            .setTitle(getString(R.string.books_remove_ask, title(r.book)))
            .setMessage(if (OwnText.mine(r.book.uri)) R.string.books_remove_own else R.string.books_remove_text)
            .setPositiveButton(R.string.books_remove) { _, _ ->
                PlayerService.remove(this, Uri.parse(r.book.uri))
                show(rows.filter { it.book.uri != r.book.uri })
            }
            .setNegativeButton(R.string.cancel, null).show()
    }

    private fun title(e: BookEntry) = e.title.ifBlank { getString(R.string.player_no_title) }

    private fun meta(r: Row): String {
        val e = r.book
        if (r.lost) return getString(R.string.books_reopen)
        val read = if (BookRules.finished(e)) getString(R.string.books_finished) else BookRules.percent(e)?.let { getString(R.string.books_percent, it) }
        return listOfNotNull(read, day(this, e.openedAt)).joinToString(" · ")
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val book: View = v.findViewById(R.id.book)
            val cover: TextView = v.findViewById(R.id.cover)
            val title: TextView = v.findViewById(R.id.title)
            val author: TextView = v.findViewById(R.id.author)
            val meta: TextView = v.findViewById(R.id.meta)
            val more: View = v.findViewById(R.id.more)
        }
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, type: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_book, parent, false))
        override fun onBindViewHolder(h: VH, i: Int) {
            val r = rows[i]; val name = title(r.book)
            h.cover.text = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: ""
            h.title.text = name
            h.author.text = r.book.author; h.author.visibility = if (r.book.author.isBlank()) View.GONE else View.VISIBLE
            h.meta.text = meta(r)
            h.book.setOnClickListener { if (r.lost) pick() else ReaderActivity.open(this@BooksActivity, Uri.parse(r.book.uri)) }
            h.book.clickLabel(getString(if (r.lost) R.string.books_pick_again else R.string.books_open_this))
            h.book.setOnLongClickListener { menu(h.more, r); true }
            h.book.clearActions()
            h.book.action(getString(R.string.books_remove)) { askRemove(r) }
            h.more.contentDescription = getString(R.string.books_more, name)
            h.more.setOnClickListener { menu(h.more, r) }
        }
    }

    private fun menu(anchor: View, r: Row) = PopupMenu(this, anchor).run {
        if (r.lost) menu.add(R.string.books_pick_again).setOnMenuItemClickListener { pick(); true }
        menu.add(R.string.books_remove).setOnMenuItemClickListener { askRemove(r); true }
        show()
    }

    companion object {
        private const val PICK = "pick"
        private const val LINK = "link"
        private const val TAB = "tab"
        private val io = Executors.newSingleThreadExecutor { Thread(it, "books-list") }

        /** День словами: сегодня, вчера или дата. */
        fun day(ctx: Context, at: Long): String = when (BookRules.day(at, System.currentTimeMillis())) {
            BookRules.Day.TODAY -> ctx.getString(R.string.books_today)
            BookRules.Day.YESTERDAY -> ctx.getString(R.string.books_yesterday)
            BookRules.Day.EARLIER -> DateFormat.format(DateFormat.getBestDateTimePattern(ctx.uiLocale, "d MMM yyyy"), Date(at)).toString()
        }

        /** Кнопка "Книги" в настройках движка. Их открывают и из настроек книги, тогда они сами лежат в задаче книг: значок показал
         * бы то, что уже на экране, поэтому там - список книг вместо всего, что под ним. */
        fun fromSettings(a: SettingsActivity): Intent {
            val base = a.getSystemService(ActivityManager::class.java).appTasks.firstNotNullOfOrNull { t ->
                runCatching { t.taskInfo }.getOrNull()?.takeIf { @Suppress("DEPRECATION") it.id == a.taskId }?.baseIntent?.component?.className }
            return if (base == null || base == SettingsActivity::class.java.name) launcher(a)
                else Intent(a, BooksActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }

        private const val ICON = "ru.kost.ruvoice.Books"

        /** То же, что значок "RuVoice Книги": плеер в своей задаче, открытая книга остается на экране. */
        private fun launcher(ctx: Context): Intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setClassName(ctx, ICON).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)

        /** Список книг; [pick] - сразу выбрать файл, [link] - сказать, что вместо текста пришла ссылка. */
        fun open(ctx: Context, pick: Boolean = false, link: Boolean = false) =
            ctx.startActivity(Intent(ctx, BooksActivity::class.java).putExtra(PICK, pick).putExtra(LINK, link).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }
}

/** Системный выбор папки. [local] - только память телефона и карта. */
internal class PickFolder(private val local: Boolean = false) : ActivityResultContracts.OpenDocumentTree() {
    override fun createIntent(context: Context, input: Uri?) = super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, local)
        .putExtra("android.content.extra.SHOW_ADVANCED", true)   // Android 6-9: иначе памяти телефона в окне не видно
}
