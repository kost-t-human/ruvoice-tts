package ru.kost.ruvoice

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.text.TextUtils
import android.view.accessibility.AccessibilityNodeInfo
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.divider.MaterialDivider
import android.view.Gravity
import android.content.Context
import android.content.Intent
import android.provider.DocumentsContract
import android.view.WindowManager
import androidx.core.text.HtmlCompat
import android.view.LayoutInflater
import android.view.MotionEvent
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.RadioGroup
import android.widget.RadioButton
import android.widget.LinearLayout
import androidx.core.widget.NestedScrollView
import java.io.IOException
import androidx.core.widget.TextViewCompat
import android.widget.ImageButton
import android.widget.TextView
import androidx.activity.result.ActivityResultCallback
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.textfield.TextInputEditText
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.reader.PickFolder
import ru.kost.ruvoice.reader.ReaderRules
import ru.kost.ruvoice.text.Rules
import ru.kost.ruvoice.text.Stress
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputLayout

/** Вкладка «Проверка»: слова, собранные сервисом при чтении (Audit), с добавлением в словарь ударений или в замены. */
class AuditFragment : PageFragment(R.layout.fragment_audit) {
    private lateinit var recycler: RecyclerView
    private lateinit var emptyView: TextView
    private val kind = Audit.Kind.NAMES
    private var hidden = false
    private lateinit var filterField: TextInputEditText
    private var items: List<Audit.Entry> = emptyList()
    /** Имена книги, из меню которой открыли экран; null - все, что собраны. Хранит экран: вкладка, с которой ушли, строится заново. */
    private var only: Set<String>? get() = (activity as? SettingsActivity)?.namesShown; set(v) { (activity as? SettingsActivity)?.namesShown = v }
    private val scanLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) scan(uri) }
    @Volatile private var scanCancelled = false
    // «Книга с ударениями»: режим знака и «э» (Prefs), затем исходник, затем куда сохранить. Пока открыт выбор
    // «куда сохранить», Android может уничтожить экран или весь процесс: исходник переживает это через
    // savedInstanceState и постоянное разрешение на чтение, иначе окно закрывалось и ничего не происходило
    private var accentIn: Uri? = null
    private val accentOut = ActivityResultCallback<Uri?> { out ->
        val src = accentIn
        when {
            out == null -> src?.let { releaseRead(it) }
            src == null -> {
                runCatching { DocumentsContract.deleteDocument(requireContext().contentResolver, out) }
                view?.let { snack(it, getString(R.string.accent_book_lost)) }
            }
            else -> accentBook(src, out)
        }
    }
    private val accentOutLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/x-fictionbook+xml"), accentOut)
    private val accentTxtLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain"), accentOut)
    private val accentInLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            accentIn = uri
            runCatching { requireContext().contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val name = getString(R.string.accent_book_file, displayName(uri).replace(AccentBatch.bookExt, ""))
            if (!requireView().picks { if (prefs.accentBookTxt) accentTxtLauncher.launch("$name.txt") else accentOutLauncher.launch("$name.fb2") }) releaseRead(uri)
        }
    }
    private fun releaseRead(uri: Uri) = AccentBatch.giveBack(requireContext(), uri)

    // "Несколько книг": выбранное сразу уходит в очередь на диск (AccentBatch), и окно выбора папки может пережить и процесс
    private val manyLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        val res = requireContext().resources; val txt = prefs.accentBookTxt   // язык имен - выбранный в приложении
        AccentBatch.pick(requireContext(), uris, BookAccent.Look(prefs), txt) { n ->
            val name = n ?: res.getString(R.string.book_default)
            name to res.getString(R.string.accent_book_file, AccentQueue.clean(name.replace(AccentBatch.bookExt, ""))) + if (txt) ".txt" else ".fb2"
        }
        pickFolder()
    }
    private val folderLauncher = registerForActivityResult(PickFolder()) { tree ->
        if (tree == null) AccentBatch.folderRefused(requireContext()) else { AccentBatch.start(requireContext(), tree); askNotify() }
    }
    private fun pickFolder() { requireView().picks { folderLauncher.launch(null) } }
    private val notify = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}   // размечать это не мешает
    private fun askNotify() {
        val ctx = requireContext()
        if (Build.VERSION.SDK_INT < 33) return
        val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        if (!ReaderRules.asksNotify(Build.VERSION.SDK_INT, granted, App.notifyAsked(ctx), false)) return
        App.setNotifyAsked(ctx)
        notify.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private var manyDialog: AlertDialog? = null
    private var manyText: TextView? = null
    /** Что сейчас в окне очереди: сменилось - окно строится заново, а ход только переписывает строку. */
    private var manyShown: Any? = null
    private fun manyKind(s: AccentBatch.State) = listOf(s.running, s.queue.stop, s.queue.failed.size, s.queue.next < 0)

    private fun showMany(s: AccentBatch.State?) {
        val row = view?.findViewById<TextView>(R.id.many) ?: return
        row.visibility = if (s == null) View.GONE else View.VISIBLE
        if (s == null) { manyDialog?.dismiss(); return }
        val text = AccentBatch.text(resources, s)
        row.text = getString(R.string.accent_many_row, getString(R.string.accent_many_title), text)
        if (manyDialog?.isShowing != true) return
        if (manyShown != manyKind(s)) many(s) else manyText?.text = text
    }

    /** Окно очереди: ход или итог, неудачные с причинами и что можно сделать. */
    private fun many(s: AccentBatch.State) {
        val ctx = requireContext(); val q = s.queue; val gap = (12 * resources.displayMetrics.density).toInt()
        manyDialog?.dismiss()
        fun line(t: CharSequence) = TextView(ctx).apply { TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_BodyLarge); text = t; isFocusable = true; setPadding(0, gap, gap, 0) }
        manyShown = manyKind(s); manyText = line(AccentBatch.text(resources, s))
        val lines = listOf(manyText!!) + q.failed.map { line(getString(R.string.accent_many_row, it.name, AccentBatch.reason(resources, it))) }
        val buttons = ArrayList<Pair<Int, () -> Unit>>()
        if (s.running) { buttons += R.string.accent_many_pause to { AccentBatch.cancel() }; buttons += R.string.close to {} }
        else {
            buttons += R.string.accent_many_remove to { AccentBatch.discard(ctx) }
            if (q.next >= 0) {
                if (q.stop == AccentQueue.Stop.FOLDER || q.stop == AccentQueue.Stop.NO_SPACE || q.folder.isEmpty()) buttons += (if (q.folder.isEmpty()) R.string.accent_many_folder else R.string.rec_other_folder) to { pickFolder() }
                if (q.folder.isNotEmpty()) buttons += R.string.rec_go_on to { AccentBatch.start(ctx); askNotify() }
            } else if (q.failed.isNotEmpty()) buttons += R.string.accent_many_again to { AccentBatch.start(ctx, again = true); askNotify() }
        }
        manyDialog = bodyDialog(R.string.accent_many_title, getString(R.string.accent_many_hint), lines, *buttons.toTypedArray())
    }

    override fun onDestroyView() { manyDialog?.dismiss(); manyDialog = null; manyText = null; super.onDestroyView() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getString(KEY_ACCENT_IN)?.let { accentIn = Uri.parse(it) }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        accentIn?.let { outState.putString(KEY_ACCENT_IN, it.toString()) }
    }
    private companion object {
        const val SCAN_BATCH = 64
        const val KEY_ACCENT_IN = "accent_in"
    }

    override fun load(v: View) {
        v.findViewById<MaterialSwitch>(R.id.namesOn).apply { isChecked = prefs.auditNames; setOnCheckedChangeListener { _, c -> prefs.auditNames = c } }
        v.findViewById<TextView>(R.id.help).setOnClickListener {
            MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.audit_help_title)
                .setMessage(HtmlCompat.fromHtml(getString(R.string.audit_help).replace("\n", "<br>"), HtmlCompat.FROM_HTML_MODE_LEGACY))
                .setPositiveButton(android.R.string.ok, null).show()
        }
        (v.findViewById<View>(R.id.showHidden).parent as LinearLayout).stackIfTight()
        v.findViewById<CheckBox>(R.id.showHidden).setOnCheckedChangeListener { _, c -> hidden = c; refresh() }
        v.findViewById<View>(R.id.clear).setOnClickListener {
            val name = getString(R.string.audit_tab_names) + if (hidden) getString(R.string.audit_hidden_suffix) else ""
            // «Имена» — и вкладка, и список ударений: говорим прямо, что словари не трогаем
            MaterialAlertDialogBuilder(requireContext()).setTitle(getString(R.string.audit_clear_confirm, name)).setMessage(R.string.audit_clear_note)
                .setPositiveButton(R.string.audit_clear) { _, _ ->
                    val before = prefs.audit.text(kind); val host = requireActivity()
                    prefs.audit.clear(kind, hidden); refresh()
                    snack(requireView(), getString(R.string.audit_cleared), 6000) { setAction(R.string.undo) { try { prefs.audit.load(kind, before) } catch (e: IOException) { view?.let { snack(it, resources.errorText(e)) } }; seen(host) }.patient() }
                }
                .setNegativeButton(R.string.cancel, null).show()
        }
        val sortAlpha = v.findViewById<ImageButton>(R.id.sortAlpha)
        fun tintSort() {
            sortAlpha.setColorFilter(MaterialColors.getColor(sortAlpha, if (prefs.auditSortAlpha) com.google.android.material.R.attr.colorPrimary else com.google.android.material.R.attr.colorControlNormal))
            sortAlpha.say(getString(if (prefs.auditSortAlpha) R.string.state_on else R.string.state_off)) // цвет TalkBack не видит
        }
        tintSort()
        sortAlpha.setOnClickListener { prefs.auditSortAlpha = !prefs.auditSortAlpha; tintSort(); refresh() }
        v.findViewById<View>(R.id.scan).setOnClickListener {
            bodyDialog(R.string.audit_scan, getString(R.string.audit_scan_help), emptyList(),
                R.string.cancel to {}, R.string.audit_scan_pick to {
                    // имена ищутся по русским словарям и морфологии: голосу другого языка собирать нечем
                    if (voiceLang(requireContext()) != "ru") snack(requireView(), getString(R.string.audit_scan_not_ru))
                    else v.picks { scanLauncher.launch(arrayOf("*/*")) }
                },
                extra = Triple(R.string.accent_book_caption, R.string.accent_book_go) { accentDialog() })
        }
        halfHead(v, v.findViewById(R.id.auditHead))
        filterField = v.findViewById(R.id.filter)
        filterField.doAfterTextChanged { refresh() }
        emptyView = v.findViewById(R.id.empty)
        recycler = v.findViewById(R.id.list)
        recycler.layoutManager = LinearLayoutManager(requireContext())
        recycler.adapter = Adapter()
        // список внутри ViewPager2: горизонтальный жест — наш (см. DictFragments.attachSwipeToDelete)
        recycler.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) rv.parent.requestDisallowInterceptTouchEvent(true)
                return false
            }
        })
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
            override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) = false
            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                // смахнутое прячем, а не удаляем — чтобы не всплывало при следующем чтении; из скрытых свайп возвращает
                items.getOrNull(vh.bindingAdapterPosition)?.let { prefs.audit.hide(kind, it.word, !hidden) }
                refresh()
            }
        }).attachToRecyclerView(recycler)
        v.findViewById<View>(R.id.many).setOnClickListener { AccentBatch.state.value?.let(::many) }
        AccentBatch.state.observe(viewLifecycleOwner, ::showMany)
        AccentBatch.recall(requireContext())
        (activity as SettingsActivity).run { namesOf.also { namesOf = null } }?.let { scanOpen(v, it) }
        refresh()
    }

    /** Имена книги [doc], открытой в плеере: выбирать файл не надо, годится книга любого формата. */
    private fun scanOpen(v: View, doc: BookDoc) {
        val ru = voiceLang(requireContext(), PlayerService.bookVoice(requireContext()) ?: prefs.voice) == "ru"
        if (ru) only = emptySet()   // до конца разбора список пуст
        // страница еще не вставлена в экран: сообщению негде показаться
        v.post {
            if (view !== v) return@post
            if (ru) scan(ofBook = true) { (doc.chapters.flatMap { it.paras } + doc.notes.values.flatten()).map { it.text } }
            else snack(v, getString(R.string.audit_scan_not_ru))
        }
    }

    override fun save(v: View) {}
    override fun onResume() { super.onResume(); if (view != null) refresh() }

    /** Имена из книги без чтения вслух. Акцентор нужен только самим именам, поэтому не конвейер сервиса по всему
     * тексту, а один проход по кандидатам (Audit.candidates) и акцентор батчами по уникальным словам: слова через
     * пробел — одно «предложение» для Stress.apply, как в сервисе, но без грамматики и BERT омографов.
     * Проценты: первая половина — проход по строкам, вторая — батчи акцентора. */
    private fun scan(uri: Uri) {
        val ctx = requireContext().applicationContext; val res = requireContext().resources
        scan { Book.text(ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: throw IllegalStateException(res.getString(R.string.err_open_file))).lines() }
    }

    /** [ofBook] - книга открыта в плеере: показать только ее имена, и собранные раньше тоже. */
    private fun scan(ofBook: Boolean = false, text: () -> List<String>) {
        val ctx = requireContext().applicationContext
        // строки — из ресурсов окна: у applicationContext на Android 6–12 язык системы, а не выбранный в «Язык и тема»
        val res = requireContext().resources
        scanCancelled = false
        val dialog = MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.audit_scan).setMessage("0 %")
            .setNegativeButton(R.string.cancel) { _, _ -> scanCancelled = true }.setCancelable(false).show()
        val live = LiveProgress(dialog)
        Thread {
            val models = SileroModels(ctx)
            val audit = prefs.audit
            val before = audit.entries(kind).size
            val names = HashSet<String>()
            val result = try {
                val lines = text()
                val d = SileroModels.data(ctx)
                // голос — русский (кнопка не пускает другие): словари, морфология и акцентор русские
                val userDict = prefs.userDict()
                val r = prefs.rules()
                val stress = Stress(d, models, userDict, Rules(r.off + setOf("gram", "homo"), r.maxLen, r.focus))
                val known = Audit.known(d, userDict)
                var shown = -1
                fun progress(pct: Int) { if (pct != shown) { shown = pct; activity?.runOnUiThread { live.show(pct, "$pct %") } } }
                // слово → сколько раз и кусок текста вокруг первого вхождения (по границам слов)
                val found = LinkedHashMap<String, Pair<Int, String>>()
                for ((i, line) in lines.withIndex()) {
                    if (scanCancelled) break
                    progress(i * 50 / lines.size)
                    for ((w, range) in Audit.candidates(line, known)) {
                        val e = found[w]
                        if (e != null) { found[w] = Pair(e.first + 1, e.second); continue }
                        found[w] = Pair(1, line)   // цитату вырежет Audit.add
                    }
                }
                val batches = found.keys.chunked(SCAN_BATCH)
                for ((i, batch) in batches.withIndex()) {
                    if (scanCancelled) break
                    progress(50 + i * 50 / batches.size)
                    for ((w, v) in batch.zip(stress.apply(batch.joinToString(" ")).split(" "))) {
                        val (count, context) = found.getValue(w)
                        if ('+' in v) { audit.add(kind, w, v, context, count, whole = ofBook); names += w }
                    }
                }
                if (ofBook) res.getString(R.string.audit_scan_book, audit.entries(kind).count { it.word in names })
                else res.getString(R.string.audit_scan_done, audit.entries(kind).size - before)
            } catch (e: Throwable) { res.errorText(e) } finally { try { audit.flush() } catch (e: IOException) { }; models.releaseIfIdle() }
            activity?.runOnUiThread {
                dialog.dismiss()
                if (view != null) { only = names.takeIf { ofBook }; refresh(); snack(requireView(), result) }
            }
        }.start()
    }

    /** Язык голоса [voice], обычно из настроек — им читается книга; голосов нет — «ru». Без SileroModels.data: зовётся с главного потока. */
    private fun voiceLang(ctx: Context, voice: String? = prefs.voice): String {
        val packs = Packs.installed(ctx.filesDir)
        return Speaker.currentName(voice, SileroModels.speakers(ctx), packs)?.let { Speaker.lang(it, packs) } ?: "ru"
    }

    private fun accentDialog() {
        val ctx = requireContext()
        val acute = RadioButton(ctx).apply { id = View.generateViewId(); setText(R.string.accent_book_acute) }
        val plus = RadioButton(ctx).apply { id = View.generateViewId(); setText(R.string.accent_book_plus) }
        val group = RadioGroup(ctx).apply { addView(acute); addView(plus); check(if (prefs.accentBookPlus) plus.id else acute.id) }
        val fb2 = RadioButton(ctx).apply { id = View.generateViewId(); setText(R.string.accent_book_fb2) }
        val txt = RadioButton(ctx).apply { id = View.generateViewId(); setText(R.string.accent_book_txt) }
        val format = RadioGroup(ctx).apply { addView(fb2); addView(txt); check(if (prefs.accentBookTxt) txt.id else fb2.id) }
        val hardE = CheckBox(ctx).apply { setText(R.string.accent_book_hard_e); isChecked = prefs.accentBookHardE }
        val abbr = CheckBox(ctx).apply { setText(R.string.accent_book_abbr); isChecked = prefs.accentBookAbbr }
        val homoOnly = CheckBox(ctx).apply { setText(R.string.accent_book_homo_only); isChecked = prefs.accentBookHomoOnly }
        fun keep() {
            prefs.accentBookTxt = format.checkedRadioButtonId == txt.id
            prefs.accentBookPlus = group.checkedRadioButtonId == plus.id
            prefs.accentBookHardE = hardE.isChecked
            prefs.accentBookAbbr = abbr.isChecked
            prefs.accentBookHomoOnly = homoOnly.isChecked
        }
        bodyDialog(R.string.accent_book, TextUtils.concat(getText(R.string.accent_book_help), "\n\n", getText(R.string.accent_many_help)), listOf(format, group, hardE, abbr, homoOnly), R.string.cancel to {},
            R.string.accent_many to {
                keep()
                // очередь одна: пока она не кончилась, показать ее
                val s = AccentBatch.state.value
                if (s != null && (s.running || s.queue.next >= 0)) many(s) else requireView().picks { manyLauncher.launch(arrayOf("*/*")) }
            },
            R.string.audit_scan_pick to { keep(); requireView().picks { accentInLauncher.launch(arrayOf("*/*")) } })
    }

    /**
     * Диалог, где кнопки, поля и текст справки — одна прокручиваемая область. Штатные кнопки при крупном шрифте
     * уезжали за экран или прокручивались отдельной полосой; здесь они сверху, [extra] (подпись, кнопка) — под чертой.
     */
    private fun bodyDialog(title: Int, message: CharSequence, views: List<View>, vararg buttons: Pair<Int, () -> Unit>, extra: Triple<Int, Int, () -> Unit>? = null): AlertDialog {
        val ctx = requireContext()
        val pad = (24 * resources.displayMetrics.density).toInt()
        lateinit var dialog: AlertDialog
        val text = TextView(ctx).apply {
            TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            this.text = message
        }
        // последняя кнопка — основное действие, с заливкой; остальные с рамкой
        val row = ButtonRow(ctx).apply {
            gravity = Gravity.END
            for ((i, b) in buttons.withIndex()) {
                val style = if (i == buttons.lastIndex) com.google.android.material.R.attr.materialButtonStyle else com.google.android.material.R.attr.materialButtonOutlinedStyle
                addView(MaterialButton(ctx, null, style).apply { setText(b.first); setOnClickListener { dialog.dismiss(); b.second() } },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = pad / 3 })
            }
        }
        val wide = { LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT) }
        // сверху кнопки и отдельное действие, под ними поля, потом черта и справка: действия видны сразу
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad, 0, pad / 2, pad / 2)
            addView(row, wide())
            // отдельное действие — под чертой, с подписью, чтобы не путалось с кнопками выше
            extra?.let { (caption, label, action) ->
                addView(MaterialDivider(ctx), wide().apply { setMargins(0, pad / 2, pad / 2, pad / 3) })
                addView(TextView(ctx).apply {
                    TextViewCompat.setTextAppearance(this, com.google.android.material.R.style.TextAppearance_Material3_TitleSmall)
                    setText(caption)
                })
                addView(MaterialButton(ctx, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                    setText(label); setOnClickListener { dialog.dismiss(); action() }
                }, wide().apply { marginEnd = pad / 2 })
            }
            views.forEach { addView(it) }
            addView(MaterialDivider(ctx), wide().apply { setMargins(0, pad / 2, pad / 2, pad / 2) })
            addView(text)
        }
        // что ниже есть ещё: полоса прокрутки не гаснет, край текста внизу затухает
        // стиль scrollViewStyle — чтобы полоса прокрутки была инициализирована: у вида из кода без него
        // isScrollbarFadingEnabled = false падает NPE в ScrollBarDrawable при первой отрисовке
        val scroll = NestedScrollView(ctx, null, android.R.attr.scrollViewStyle).apply {
            isVerticalScrollBarEnabled = true; isScrollbarFadingEnabled = false
            isVerticalFadingEdgeEnabled = true; setFadingEdgeLength(pad * 2)
            addView(box)
        }
        dialog = MaterialAlertDialogBuilder(ctx).setTitle(title).setView(scroll).show()
        return dialog
    }

    /** Кнопки в строку, а если не влезают — столбиком, как у кнопок диалога. */
    private class ButtonRow(ctx: Context) : LinearLayout(ctx) {
        override fun onMeasure(widthSpec: Int, heightSpec: Int) {
            orientation = HORIZONTAL
            super.onMeasure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), heightSpec)
            orientation = if (measuredWidth <= MeasureSpec.getSize(widthSpec)) HORIZONTAL else VERTICAL
            super.onMeasure(widthSpec, heightSpec)
        }
    }

    private fun displayName(uri: Uri): String = AccentBatch.name(requireContext(), uri) ?: getString(R.string.book_default)

    /** Книга целиком через конвейер сервиса (BookAccent), по абзацам; прервали или упало — недописанный файл удаляется. */
    private fun accentBook(src: Uri, out: Uri) {
        val ctx = requireContext().applicationContext
        val res = requireContext().resources
        val asTxt = prefs.accentBookTxt
        scanCancelled = false
        val dialog = MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.accent_book).setMessage(R.string.accent_book_loading)
            .setNegativeButton(R.string.cancel) { _, _ -> scanCancelled = true }.setCancelable(false).show()
        val live = LiveProgress(dialog)
        // на час работы экран не гасим: в фоне процесс могут прибить
        activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Thread {
            var ok = false
            val result = try {
                val bytes = ctx.contentResolver.openInputStream(src)?.use { it.readBytes() } ?: throw IllegalStateException(res.getString(R.string.err_open_file))
                // абзацы идут быстрее процента: счётчик обновляем и по времени, чтобы было видно, что работа идёт
                var shownAt = 0L; var shownPct = -1
                val done = BookAccent.make(ctx, bytes, displayName(src).replace(AccentBatch.bookExt, "")) { i, n ->
                    val pct = if (n == 0) 100 else i * 100 / n
                    val now = System.currentTimeMillis()
                    if (pct != shownPct || now - shownAt >= 400) {
                        shownPct = pct; shownAt = now
                        activity?.runOnUiThread { live.show(pct, res.getString(R.string.accent_book_progress, pct, i, n)) }
                    }
                    !scanCancelled
                }
                if (done == null) res.getString(R.string.accent_book_cancelled) else {
                    val text = if (asTxt) BookAccent.txt(done) else done
                    ctx.contentResolver.openOutputStream(out, "wt")?.use { it.write(text.toByteArray()) } ?: throw IllegalStateException(res.getString(R.string.err_write_failed))
                    ok = true
                    res.getString(R.string.accent_book_done)
                }
            } catch (e: Throwable) { res.errorText(e) }
            if (!ok) runCatching { DocumentsContract.deleteDocument(ctx.contentResolver, out) }
            AccentBatch.giveBack(ctx, src)
            activity?.runOnUiThread {
                activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                dialog.dismiss()
                if (view != null) snack(requireView(), result)
            }
        }.start()
    }

    /** Вернули "Отменить": вкладку [host] за это время могли построить заново, показать на той, что есть. */
    private fun seen(host: FragmentActivity) { (alive(host) as AuditFragment?)?.refresh() }

    private fun refresh() {
        val query = filterField.text?.toString()?.trim().orEmpty(); val only = only
        // "Очистить" стерло бы и имена других книг, а их здесь не видно
        view?.findViewById<View>(R.id.clear)?.visibility = if (only == null) View.VISIBLE else View.GONE
        items = prefs.audit.entries(kind, hidden).filter { (only == null || it.word in only) && (query.isEmpty() || it.word.contains(query, ignoreCase = true)) }
            .sortedWith(if (prefs.auditSortAlpha) compareBy(Dicts.COLLATOR) { it.word } else compareByDescending<Audit.Entry> { it.count }.thenBy(Dicts.COLLATOR) { it.word })
        val none = query.isNotEmpty() && items.isEmpty(); val say = getString(if (none) R.string.library_not_found else if (hidden) R.string.audit_empty_hidden else if (only != null) R.string.audit_empty_book else R.string.audit_empty)
        emptyView.accessibilityLiveRegion = if (none) View.ACCESSIBILITY_LIVE_REGION_POLITE else View.ACCESSIBILITY_LIVE_REGION_NONE
        if (emptyView.text.toString() != say) emptyView.text = say
        emptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        // пустой список прячем, как в DictFragments: иначе чтец встаёт на фокусируемый список без слов и молчит
        recycler.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        recycler.adapter?.notifyDataSetChanged()
    }

    /** Строка [at] ушла из списка: фокус чтеца на ту, что встала на ее место. */
    private fun spoken(at: Int) = if (items.isEmpty()) emptyView.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null).let {} else recycler.speakRow(at.coerceAtMost(items.size - 1))

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val word: TextView = v.findViewById(R.id.word)
            val context: TextView = v.findViewById(R.id.context)
            val play: ImageButton = v.findViewById(R.id.play)
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_audit, parent, false))
        override fun getItemCount() = items.size
        override fun onBindViewHolder(holder: VH, position: Int) {
            val e = items[position]
            val shownWord = DictLines.accentDisplay(e.variant)
            holder.word.text = if (e.count > 1) getString(R.string.audit_count, shownWord, resources.getQuantityString(R.plurals.audit_times, e.count, e.count)) else shownWord
            holder.context.text = e.context
            holder.itemView.setOnClickListener { showDialog(e) }
            holder.play.setOnClickListener { btn -> (activity as SettingsActivity).preview(btn, e.variant) }
            holder.play.contentDescription = getString(R.string.preview_word, shownWord)
            // TalkBack: свайп «скрыть/вернуть» — действием в меню
            holder.itemView.clearActions()
            holder.itemView.clickLabel(getString(R.string.audit_to_dict))
            holder.itemView.action(getString(if (hidden) R.string.audit_unhide else R.string.audit_hide)) {
                val at = holder.bindingAdapterPosition; prefs.audit.hide(kind, e.word, !hidden); refresh(); spoken(at)
            }
        }
    }

    /** Слово в словарь: «Ударение» — гласная чипом (предвыбрана та, что поставила модель), «Замена» — поле «На что»
     * с самим словом (дописать «ё» или «+»). Режим и списки назначения запоминаются; «Системный» не предлагается. */
    private fun showDialog(e: Audit.Entry) {
        val ctx = requireContext()
        val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_audit, null)
        view.findViewById<TextView>(R.id.context).text = e.context
        val chips = view.findViewById<ChipGroup>(R.id.chips)
        val modelPos = e.variant.indexOf('+')
        for (pos in DictLines.vowelPositions(e.word)) {
            val chip = LayoutInflater.from(ctx).inflate(R.layout.item_chip, chips, false) as Chip
            chip.id = View.generateViewId()
            chip.showStress(e.word, pos)
            chip.tag = pos
            chips.addView(chip)
            if (pos == modelPos) chip.isChecked = true
        }
        val valueLayout = view.findViewById<TextInputLayout>(R.id.valueLayout)
        val valueField = view.findViewById<TextInputEditText>(R.id.value)
        valueField.setText(e.word)
        valueLayout.setEndIconOnClickListener { btn -> valueField.text.toString().takeIf { it.isNotBlank() }?.let { (activity as SettingsActivity).preview(btn, it) } }
        listOf(R.id.listenModel, R.id.modeStress).forEach { (view.findViewById<View>(it).parent as LinearLayout).stackIfTight() }
        fun selectedPos() = chips.checkedChipId.takeIf { it != View.NO_ID }?.let { chips.findViewById<Chip>(it)?.tag as? Int }
        // без словаря, как в StressFragment: иначе Stress.userDictPass подменит выбранное ударение
        val nodict = Bundle().apply { putString("ruvoice.nodict", "1") }
        val listenRow = view.findViewById<View>(R.id.listenRow)
        view.findViewById<Button>(R.id.listenModel).setOnClickListener { btn -> (activity as SettingsActivity).preview(btn, e.variant, nodict) }
        view.findViewById<Button>(R.id.listenStressed).setOnClickListener { btn ->
            selectedPos()?.let { pos -> (activity as SettingsActivity).preview(btn, e.word.substring(0, pos) + "+" + e.word.substring(pos), nodict) }
        }
        val target = view.findViewById<MaterialAutoCompleteTextView>(R.id.target).apply { opensFromKeyboard() }
        val mode = view.findViewById<MaterialButtonToggleGroup>(R.id.mode)
        fun replaceMode() = mode.checkedButtonId == R.id.modeReplace
        fun lists() = prefs.dictFiles(if (replaceMode()) Dicts.Kind.REPLACE else Dicts.Kind.STRESS).map { Dicts.name(it) }.filter { !Dicts.isSystem(it) }
        fun switchMode() {
            val replace = replaceMode()
            chips.visibility = if (replace) View.GONE else View.VISIBLE
            listenRow.visibility = chips.visibility
            view.findViewById<View>(R.id.chipsLabel).visibility = chips.visibility
            valueLayout.visibility = if (replace) View.VISIBLE else View.GONE
            val names = lists()
            target.setSimpleItems(names.map { ctx.dictLabel(it) }.toTypedArray())
            target.setText(ctx.dictLabel((if (replace) prefs.auditReplaceDict else prefs.auditDict(kind)).takeIf { it in names } ?: names.firstOrNull() ?: Dicts.MAIN), false)
        }
        mode.check(if (prefs.auditReplace) R.id.modeReplace else R.id.modeStress)
        mode.addOnButtonCheckedListener { _, _, isChecked -> if (isChecked) switchMode() }
        switchMode()
        val dialog = MaterialAlertDialogBuilder(ctx).setTitle(DictLines.accentDisplay(e.variant)).setView(view)
            .setPositiveButton(R.string.save) { _, _ ->
                val replace = replaceMode(); prefs.auditReplace = replace
                // в поле подпись (dictLabel), имя файла — по ней
                val name = target.text.toString().let { t -> lists().firstOrNull { ctx.dictLabel(it) == t } ?: t }.ifBlank { Dicts.MAIN }
                val line = if (replace) {
                    val value = valueField.text.toString().trim().filter { it != '=' }.ifBlank { return@setPositiveButton }
                    prefs.auditReplaceDict = name
                    DictLines.formatReplace(e.word, value, false)
                } else {
                    val pos = selectedPos() ?: return@setPositiveButton
                    prefs.setAuditDict(kind, name)
                    DictLines.formatStress(e.word, pos)
                }
                val dict = if (replace) Dicts.Kind.REPLACE else Dicts.Kind.STRESS
                val left = try { Dicts.appendLine(ctx.filesDir, dict, name, line); prefs.audit.remove(kind, e.word) }
                    catch (x: IOException) { snack(requireView(), ctx.errorText(x)); return@setPositiveButton } finally { val at = items.indexOf(e); refresh(); spoken(at.coerceAtLeast(0)) }
                val host = requireActivity()
                val shown = if (replace) line.substringAfter(" = ") else DictLines.accentDisplay(line.substringAfter(' '))
                snack(requireView(), getString(R.string.audit_added, shown, ctx.dictLabel(name)), 6000) {
                    setAction(R.string.undo) {
                        // только своя строка и своя запись: словарь и список за эти секунды могли дополнить
                        try { Dicts.removeLine(ctx.filesDir, dict, name, line); left?.let { prefs.audit.restore(kind, it) } }
                        catch (x: IOException) { view?.let { snack(it, ctx.errorText(x)) } }
                        seen(host)
                    }.patient()
                }
            }
            .setNegativeButton(R.string.cancel, null).show()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)   // иначе клавиатура закрывает "Сохранить"
        // пустая замена или ни одной гласной — «Сохранить» неактивна: иначе окно молча закрывалось без записи,
        // а с чтецом и не понять, что ничего не сохранилось
        val save = dialog.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
        fun validate() {
            save.isEnabled = if (replaceMode()) valueField.text.toString().any { it != '=' && !it.isWhitespace() } else selectedPos() != null
        }
        valueField.doAfterTextChanged { validate() }
        chips.setOnCheckedStateChangeListener { _, _ -> validate() }
        mode.addOnButtonCheckedListener { _, _, isChecked -> if (isChecked) validate() }
        validate()
    }
}
