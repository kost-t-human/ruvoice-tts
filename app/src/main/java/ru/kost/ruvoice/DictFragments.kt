package ru.kost.ruvoice

import android.content.Context
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityManager
import androidx.core.os.ConfigurationCompat
import androidx.core.text.HtmlCompat
import androidx.core.text.buildSpannedString
import androidx.core.text.color
import android.text.InputFilter
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.descendants
import androidx.core.view.doOnNextLayout
import androidx.core.widget.NestedScrollView
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import ru.kost.ruvoice.reader.ChangesDialog
import ru.kost.ruvoice.reader.RepeatsDialog
import ru.kost.ruvoice.reader.keepButtons
import ru.kost.ruvoice.reader.rowText
import ru.kost.ruvoice.text.Replacements

/** Имя списка для показа: встроенные (Dicts.MAIN, SYSTEM, REMOVED, NAMES) на диске по-русски, на экране — на языке интерфейса.
 * Системный пака — «Системный (белорусский)»; тогда и русский, если на телефоне есть пак другого языка, — «Системный (русский)». */
fun Context.dictLabel(name: String): String = when (name) {
    Dicts.MAIN -> getString(R.string.dict_main)
    Dicts.SYSTEM -> if (Packs.installed(filesDir).any { it.lang != "ru" }) getString(R.string.dict_system_lang, langName("ru")) else getString(R.string.dict_system)
    Dicts.REMOVED -> getString(R.string.dict_removed); Dicts.NAMES -> getString(R.string.dict_names)
    else -> Dicts.packLang(name)?.let { getString(R.string.dict_system_lang, langName(it)) } ?: name
}

/** Название языка на языке интерфейса: «белорусский», «Belarusian». */
fun Context.langName(lang: String): String = Locale(lang).getDisplayLanguage(ConfigurationCompat.getLocales(resources.configuration)[0] ?: Locale.getDefault())

/**
 * Общая часть вкладок «Ударения» и «Замены». У каждой вкладки несколько именных списков
 * (Dicts): сверху выбор текущего и меню «⋮» (включить, переименовать, удалить, новый,
 * импорт, экспорт). Файл текущего списка хранится как список сырых строк (DictSheet, DictRows) —
 * комментарии и пустые строки сохраняются как есть и не показываются. Разбор строк
 * и порядок сортировки считаются один раз, правка встаёт в готовый порядок: списки бывают на
 * сотню тысяч строк. Читается, пишется и ищет список в фоне; обычный успевает за доли секунды, что его
 * ждёт главный поток, и на экране всё меняется разом. Видимый
 * список (found) пересчитывается при любом изменении строк/фильтра, без
 * DiffUtil. Поиск по умолчанию идёт и по другим спискам вида (область — меню в поле поиска):
 * их строки (extra) идут после своих с подписью имени списка, тап открывает тот список и
 * редактор строки. Свайп удаляет строку с Undo (в системном — переносит в «Системный удалённые»,
 * там — возвращает в системный), FAB открывает диалог добавления. После каждой
 * правки и переключения списков кэш словарей (DictCache) греется в фоне; индикатор виден,
 * только если прогрев длится дольше 150 мс.
 */
abstract class DictListFragment(layout: Int) : PageFragment(layout) {
    protected abstract val kind: Dicts.Kind
    protected abstract val emptyHintRes: Int
    /** Подпись «+» для TalkBack: что именно добавится. */
    protected abstract val addLabelRes: Int
    /** Текст справки вкладки — открывается попапом по ссылке над поиском; заголовок — имя вкладки. */
    protected abstract val helpRes: Int
    protected abstract val helpTitleRes: Int
    /** true — видимый список сортируется по sortKey (ударения, это словарь); false — порядок
     * файла важен и сохраняется как есть (замены: длинные ключи должны идти раньше). */
    protected open val sorted: Boolean = false
    protected open fun sortKey(parsed: Any): String = ""

    /** Файл списка, который на экране: текущим другое окно тем временем могло выбрать не его. */
    protected val file: File get() = opened ?: prefs.current(kind)
    /** Системный список и его удалённые: смотреть и смахивать строки можно, править и удалять — нет. */
    protected val readOnly: Boolean get() = Dicts.isSystem(Dicts.name(file))
    private val main = Handler(Looper.getMainLooper())
    private val how by lazy { DictRows.How(::parseLine, if (sorted) ::sortKey else null) }
    private val sheet by lazy { DictSheet(how, { main.post(it) }) }
    /** Что на экране: номера строк списка [rows] после фильтра и найденные поиском строки других списков (имя списка, разбор) — в адаптере
     * после них. Поиск в фоне, и список за это время могли поправить: номера годятся только для своих [rows]. */
    private class Found(val rows: DictRows, val shown: List<Int>, val extra: List<Pair<String, Any>>)
    private var found: Found? = null
    private var find: Later<*>? = null
    /** Разобранные строки других списков по имени, в порядке показа; читаются при первом поиске
     * по ним и сбрасываются в loadLines. Системный — 100 тыс. строк, ~полсекунды один раз,
     * столько же стоит открыть его самого. Пополняет поиск; сбросить - только новым: начатый поиск допишет в прежний. */
    private var others = ConcurrentHashMap<String, List<Any>>()
    private fun forget(name: String) { others = ConcurrentHashMap(others).apply { remove(name) } }

    protected val lineCount get() = sheet.rows.lines.size
    protected fun line(index: Int) = sheet.rows.lines[index]
    /** Разобранная строка (результат parseLine), null — комментарий/пустая/битая. */
    protected fun parsedAny(index: Int): Any? = sheet.rows.parsed[index]
    protected abstract fun parseLine(line: String): Any?
    protected abstract fun matches(parsed: Any, query: String): Boolean
    protected abstract fun createAdapter(): RecyclerView.Adapter<*>
    /** Диалог строки: null — добавить новую. */
    protected abstract fun showDialog(editIndex: Int?)
    /** Строка, с которой откроется окно новой: ее начали в книге. */
    protected var seed: String? = null

    protected val rowCount get() = found?.run { shown.size + extra.size } ?: 0
    /** Позиция адаптера → (имя списка, null для открытого; разбор строки). */
    protected fun item(position: Int): Pair<String?, Any> = found!!.run { if (position < shown.size) null to rows.parsed[shown[position]]!! else extra[position - shown.size] }
    /** Тап по строке другого списка: открыть тот список (поиск остаётся) и редактор этой строки. */
    protected fun openIn(name: String, parsed: Any) {
        prefs.setCurrent(kind, name)
        loadLines { if (!readOnly) (0 until lineCount).firstOrNull { parsedAny(it) == parsed }?.let { showDialog(it) } }
    }
    /** Тап по строке открытого списка. */
    protected fun openRow(position: Int) { if (!readOnly) row(position)?.let { (i, line) -> place(i, line)?.let { showDialog(it) } } }
    /** Строка на экране: ее номер и она сама, как показана; null - строка другого списка или уже не на экране. */
    private fun row(position: Int) = found?.run { shown.getOrNull(position)?.let { it to rows.lines[it] } }
    /** Правку записывать в строки, какие они сейчас: список еще читается - дождаться. */
    protected fun ready() { sheet.loaded() }
    /** Где теперь строка, которая на месте [index] была [line]: окно правки открыто долго, список под ним могли перечитать. Нет ее - сказать, null. */
    protected fun place(index: Int, line: String): Int? {
        ready()
        return sheet.rows.at(index, line).takeIf { it >= 0 } ?: run { refresh(); snack(getString(R.string.dict_changed)); null }
    }
    /** Подпись строки из другого списка: «слово, Системный», имя приглушённым. Запятая, не «·»: чтец с правилом
     * «Служебные символы словами» прочёл бы «точка посередине». */
    protected fun labeled(text: CharSequence, list: String?, view: TextView): CharSequence = if (list == null) text else buildSpannedString {
        append(text); color(MaterialColors.getColor(view, com.google.android.material.R.attr.colorOnSurfaceVariant)) { append(", " + view.context.dictLabel(list)) }
    }

    private lateinit var recycler: RecyclerView
    private lateinit var filterField: TextInputEditText
    private lateinit var emptyView: TextView
    private lateinit var nameField: MaterialAutoCompleteTextView
    private lateinit var onSwitch: MaterialSwitch
    private lateinit var hintView: TextView
    private lateinit var addButton: FloatingActionButton

    /** Каким выгрузить список; REGEX - строки, которых нет в выгрузке для Демагога. */
    private enum class Export { PLAIN, DEMAGOG, REGEX }
    /** Какой список и как выгружается: файл выбирают в чужом окне, а это за то время могут пересоздать. */
    private var exporting: Pair<File, Export>? = null
    private val exportLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val (from, how) = exporting ?: return@registerForActivityResult
        exporting = null
        if (uri != null) export(from, how, uri)
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        savedInstanceState?.getStringArray("export")?.let { (path, how) -> exporting = File(path) to Export.valueOf(how) }
    }
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        exporting?.let { (from, how) -> outState.putStringArray("export", arrayOf(from.path, how.name)) }
    }

    private fun launchExport(from: File, how: Export) {
        exporting = from to how
        requireView().picks { exportLauncher.launch(Dicts.name(from) + if (how == Export.REGEX) "-regex.txt" else ".txt") }
    }

    /** Записать список [from] в выбранный файл. В фоне: в списке бывает сто тысяч строк, а файл лежит и в облаке. */
    private fun export(from: File, how: Export, uri: Uri) {
        val cr = requireContext().applicationContext.contentResolver
        Thread {
            val got = runCatching {
                var skipped = 0
                val bytes = synchronized(Dicts.writing) { from.readBytes() }.let { b ->
                    if (how == Export.PLAIN) return@let b
                    val (text, regex) = Dicts.toDemagog(b.toString(Charsets.UTF_8).lines(), kind)
                    if (how == Export.REGEX) regex.joinToString("\n", postfix = "\n").toByteArray() else Dicts.demagogBytes(text).also { skipped = regex.size }
                }
                (cr.openOutputStream(uri, "wt") ?: throw UserError("файл не открылся", R.string.err_write_file)).use { it.write(bytes) }
                skipped
            }
            main.post {
                if (view != null) got.fold({ skipped ->
                    snack(getString(R.string.dict_exported))
                    if (skipped > 0) MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.dict_regex_title).setMessage(getString(R.string.dict_regex_skipped, skipped))
                        .setPositiveButton(R.string.dict_regex_save) { _, _ -> launchExport(from, Export.REGEX) }.setNegativeButton(R.string.cancel, null).show()
                }) { snack(resources.errorText(it)) }
            }
        }.start()
    }
    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importFrom(uri)
    }

    override fun load(v: View) {
        recycler = v.findViewById(R.id.list)
        emptyView = v.findViewById(R.id.empty)
        v.findViewById<TextView>(R.id.help).setOnClickListener {
            MaterialAlertDialogBuilder(requireContext()).setTitle(helpTitleRes).setMessage(getString(helpRes) + "\n\n" + getString(R.string.system_swipe_help))
                .setPositiveButton(android.R.string.ok, null).show()
        }
        v.findViewById<View>(R.id.check).setOnClickListener { showCheckDialog() }
        filterField = v.findViewById(R.id.filter)
        // область поиска: меню по кнопке в конце поля, выбранная — в подписи поля («Поиск · все списки»),
        // при не «этот список» кнопка цветом акцента
        val filterLayout = v.findViewById<TextInputLayout>(R.id.filterLayout)
        val scopeTitles = resources.getStringArray(R.array.search_scopes)
        fun showScope() {
            val scope = scope()
            filterLayout.hint = getString(R.string.filter_scope_hint, scopeTitles[scope.ordinal])
            filterLayout.endIconContentDescription = getString(R.string.search_scope_now, scopeTitles[scope.ordinal]) // цвет значка TalkBack не видит
            filterLayout.setEndIconTintList(ColorStateList.valueOf(MaterialColors.getColor(filterLayout,
                if (scope == Dicts.Scope.CURRENT) com.google.android.material.R.attr.colorControlNormal else com.google.android.material.R.attr.colorPrimary)))
        }
        showScope()
        filterLayout.setEndIconOnClickListener { anchor ->
            val popup = PopupMenu(UiLook.menu(requireContext()), anchor)
            for (s in Dicts.Scope.values()) popup.menu.add(0, s.ordinal, s.ordinal, scopeTitles[s.ordinal].replaceFirstChar { it.uppercase() }).isChecked = s == scope()
            popup.menu.setGroupCheckable(0, true, true)
            popup.setOnMenuItemClickListener { asked = null; prefs.setSearchScope(kind, Dicts.Scope.values()[it.itemId]); showScope(); refresh(); true }
            popup.show()
        }
        // шапка выше страницы (телефон лежа, крупный шрифт): поиск наверх, иначе он под нижним краем. Набирают - не трогать
        val head = v.findViewById<LinearLayout>(R.id.dictHead); val home = head.indexOfChild(filterLayout)
        halfHead(v, head, { if (head.indexOfChild(filterLayout) == 0) filterLayout.bottom else 0 }) { tall ->
            val at = if (tall) 0 else home
            if (head.indexOfChild(filterLayout) != at && !filterField.hasFocus()) head.post { if (!filterField.hasFocus()) { head.removeView(filterLayout); head.addView(filterLayout, at) } }
        }
        nameField = v.findViewById(R.id.dictName)
        nameField.opensFromKeyboard()
        nameField.setOnItemClickListener { _, _, pos, _ ->
            prefs.setCurrent(kind, Dicts.name(prefs.dictFiles(kind)[pos]))
            loadLines()
        }
        v.findViewById<View>(R.id.dictMenu).setOnClickListener { showMenu(it) }
        onSwitch = v.findViewById(R.id.dictOn)
        hintView = v.findViewById(R.id.dictHint)
        onSwitch.setOnCheckedChangeListener { _, checked ->
            val name = Dicts.name(file)
            val off = prefs.off(kind)
            if ((name in off) == !checked) return@setOnCheckedChangeListener // это loadLines выставил
            prefs.setOff(kind, if (checked) off - name else off + name); prefs.setCurrent(kind, name)
            loadLines(); warm()
        }
        recycler.layoutManager = LinearLayoutManager(requireContext())
        recycler.adapter = createAdapter()
        filterField.doAfterTextChanged { if (asked != null) { if (it.toString() != asked) asked = null; showScope() }; refresh() }
        addButton = v.findViewById<FloatingActionButton>(R.id.add).apply { contentDescription = getString(addLabelRes); setOnClickListener { showDialog(null) } }
        attachSwipeToDelete()
        // Файл могли поменять извне (импорт настроек + recreate, Task 25) — читаем заново,
        // не кэшируем между пересозданиями. Открыли ради одной строки (из книги) - сразу она
        val one = (activity as? SettingsActivity)?.run { toOpen?.takeIf { it.first == kind }?.also { toOpen = null } }
        loadLines { one?.let { (_, l) ->
            val i = (0 until lineCount).lastOrNull { line(it) == l }
            if (i != null) v.post { if (view != null) if (readOnly) search(Dicts.key(kind, l)!!) else showDialog(i) }
            else if ((activity as SettingsActivity).adds && !readOnly) v.post { if (view != null) { seed = l; showDialog(null) } }
        } }
        warm()
    }
    override fun onDestroyView() { find?.drop(); super.onDestroyView() }

    /** Показать поиском строки с этим ключом: на правку одну не открыть. */
    private fun search(key: String) { asked = key.removePrefix("~"); filterField.setText(asked) }
    /** Недавняя правка: ее строка, какой она стала. Строку удалили или их несколько - поиск. */
    private fun openRecent(r: Dicts.Recent) {
        val open = { (0 until lineCount).filter { Dicts.key(kind, line(it)) == r.key }.singleOrNull()?.let { showDialog(it) } ?: search(r.key) }
        if (r.list != Dicts.name(file)) { prefs.setCurrent(kind, r.list); loadLines(open) } else { sheet.loaded(); open() }
    }
    /** Строка открытого списка с этим ключом, а когда их несколько - все поиском. */
    private fun openKey(key: String) {
        sheet.loaded()
        (0 until lineCount).filter { Dicts.key(kind, line(it)).equals(key, true) }.singleOrNull()?.let { showDialog(it) } ?: search(key)
    }

    @VisibleForTesting internal var repeats: RepeatsDialog? = null; private set
    /** Убрать строки [drop] списка [name], каким он был при проверке ([was]). Прежний остается рядом, выключенный. */
    private fun clean(name: String, was: String, drop: Set<Int>) {
        val ctx = requireContext(); val root = ctx.filesDir; val host = requireActivity()
        // копия включена хоть в одном профиле - и там она перебьет сам список
        fun off(change: (Set<String>) -> Set<String>) = Profiles(ctx).everywhere { ProfileData.off(it, kind, change) }
        fun tab() = alive(host) as DictListFragment?
        fun reload() { tab()?.run { loadLines(); warm() } }
        fun attempt(f: () -> Boolean): Boolean {
            val done = try { f() } catch (e: java.io.IOException) { reload(); tab()?.run { snack(getString(R.string.err_write_file)) }; return false }
            reload(); if (!done) tab()?.run { snack(getString(R.string.dict_changed)) }
            return done
        }
        sheet.persist()   // правку, которая еще пишется, чистка увидит и не затрет
        var copy = ""
        if (!attempt { Dicts.clean(root, kind, name, was, drop, getString(R.string.repeats_copy, ctx.dictLabel(name).take(40))) { off { l -> l + it } }?.also { copy = it } != null }) return
        snack(recycler, getString(R.string.repeats_removed, drop.size, copy), 10_000) {
            setTextMaxLines(5)
            setAnchorView(requireView().findViewById<View>(R.id.add))
            setAction(R.string.undo) {
                if (attempt { Dicts.unclean(root, kind, name, was, DictClean.without(was, drop), copy) }) off { it - copy }
            }
            patient()
        }
    }

    /** Записать правку строки [line] ([was] - какой она была): удалась - она среди недавних. */
    protected fun saveLine(line: String, was: String?) {
        // чтец ушел в окно правки, и своей строки ему не вернуть: список обновлен. Поставить его на записанную
        if (requireContext().getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled) back = {
            val p = parseLine(line); (0 until rowCount).firstOrNull { item(it) == (null to p) }?.let(recycler::speakRow)
        }
        refresh(); val name = Dicts.name(file); val root = requireContext().filesDir; commit { Dicts.remember(root, kind, name, line, was) } }
    /** Что ищет само приложение: по всем спискам, какую бы область ни выбрали на вкладке. */
    private var asked: String? = null
    private fun scope() = if (asked != null) Dicts.Scope.ALL else prefs.searchScope(kind)

    override fun save(v: View) { persist(quiet = true) }

    /** «Проверка» дописывает слова прямо в файл списка; правки вкладки уже записаны (onPause), так что перечитать безопасно. */
    override fun onResume() { super.onResume(); if (view != null && !sheet.loading && !sheet.fresh(prefs.current(kind))) loadLines() }
    private var opened: File? = null

    /** Прочесть открытый список; [then] - когда он на экране. Ушли или открыли другой - не зовется. */
    private fun loadLines(then: () -> Unit = {}) {
        val f = prefs.current(kind); val again = opened == f; opened = f
        others = ConcurrentHashMap()
        val off = prefs.off(kind)
        val names = prefs.dictFiles(kind).map { Dicts.name(it) }
        nameField.setSimpleItems(names.map { requireContext().dictLabel(it).let { l -> if (it in off) getString(R.string.dict_off_suffix, l) else l } }.toTypedArray())
        val name = Dicts.name(f)
        val label = requireContext().dictLabel(name)
        nameField.setText(if (name in off) getString(R.string.dict_off_suffix, label) else label, false)
        onSwitch.isChecked = name !in off
        onSwitch.setText(if (name in off) R.string.dict_off else R.string.dict_on)
        // удалённые в чтении не участвуют никогда — выключать нечего
        onSwitch.visibility = if (name == Dicts.REMOVED) View.GONE else View.VISIBLE
        val packLang = Dicts.packLang(name)
        hintView.apply {
            visibility = if (packLang == null) View.GONE else View.VISIBLE
            if (packLang != null) text = getString(R.string.dict_pack_hint, context.langName(packLang))
        }
        addButton.visibility = if (readOnly) View.GONE else View.VISIBLE
        // системный собирается из полной копии без удалённых (Dicts.rebuildSystem); переписывать его
        // из строк вкладки незачем — только сдвинуло бы mtime и заставило заново разбирать 100 тыс. строк. Системный пака —
        // копия его stress.txt (Dicts.syncPacks), не пишем тоже. «Системный удалённые» пишем: смахивание там правит его
        sheet.open(f, own = name != Dicts.SYSTEM && packLang == null) { e ->
            if (view == null) return@open
            addButton.isEnabled = e == null
            emptyView.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
            hint = e?.let(resources::errorText) ?: getString(if (name == Dicts.REMOVED) R.string.removed_empty_hint else emptyHintRes); emptyView.text = hint
            back = if (again) hold() else null
            refresh()
            if (e == null) then() else snack(resources.errorText(e))
            if (warmLater) warm()
        }
        if (!sheet.loaded(DictSheet.SOON_LOAD) && lineCount == 0) {
            addButton.isEnabled = false
            refresh()   // текст - после: чтец скажет его, только если он сменился у видимого
            emptyView.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE; emptyView.setText(R.string.dict_loading)
        }
    }

    /** Что сказать, когда список и правда пуст. */
    private var hint: CharSequence = ""
    private var back: (() -> Unit)? = null
    /** Список перечитали: строка под чтецом, а без него верхняя, остается на своем месте, хотя номер у нее мог стать другим. */
    private fun hold(): (() -> Unit)? {
        val spoken = recycler.descendants.firstOrNull { it.isAccessibilityFocused }
        val row = spoken?.let(recycler::findContainingItemView) ?: recycler.getChildAt(0) ?: return null
        val pos = recycler.getChildAdapterPosition(row).takeIf { it in 0 until rowCount } ?: return null
        val item = item(pos); val top = row.top - recycler.paddingTop
        return {
            val at = if (pos < rowCount && item(pos) == item) pos else (0 until rowCount).firstOrNull { item(it) == item } ?: minOf(pos, rowCount - 1)
            if (at >= 0) {
                (recycler.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(at, top)
                if (spoken != null) recycler.doOnNextLayout { recycler.post {
                    val v = recycler.findViewHolderForAdapterPosition(at)?.itemView
                    (v?.findViewById<View>(spoken.id) ?: v)?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
                } }
            }
        }
    }

    /** Все правки на диске. Зовется и из onPause/save (где view есть), и там, где дальше нужен сам файл.
     * false - файл тем временем изменили в другом окне (книга на второй половине экрана): чужое не затерто, правки отсюда
     * не записались, и об этом сказано; [quiet] - правок и не было. Или не записалось: место кончилось. */
    protected fun persist(quiet: Boolean = false): Boolean { val end = sheet.persist(); return told(end, quiet).also { warm() } }
    /** Правка уже на экране: записать, [then] - когда она на диске. К тому времени view может и не быть
     * (например, Undo в Snackbar сработал после ухода со страницы). */
    private fun commit(then: () -> Unit) = sheet.commit { end -> if (told(end)) then(); warm() }
    private fun told(end: DictSheet.End, quiet: Boolean = false): Boolean {
        if (view != null) when (end) {
            DictSheet.End.OK -> {}
            DictSheet.End.CHANGED -> { loadLines(); if (!quiet) snack(getString(R.string.dict_changed)) }
            DictSheet.End.FAILED -> snack(getString(R.string.dict_not_saved))
        }
        return end == DictSheet.End.OK
    }

    protected fun setLine(index: Int, line: String) = sheet.edit { set(index, line) }
    protected fun addLine(line: String) = sheet.edit { insert(lines.size, line) }
    protected fun removeLine(index: Int) = sheet.edit { remove(index) }

    /** То же слово или тот же ключ замены. */
    protected abstract fun same(a: Any, b: Any): Boolean
    /** Куда встанет строка [line], которую правят на месте [at] (null - новая; ответ null - в конец), и какие строки с тем же словом при этом
     * уйдут, с последней. Действует из одинаковых последняя, так что остаться должна одна: иначе правка первой ничего бы не меняла. */
    private fun spot(at: Int?, line: String): Pair<Int?, List<Int>> {
        val p = parseLine(line); val twins = if (p == null) emptyList() else (0 until lineCount).filter { i -> parsedAny(i)?.let { same(it, p) } == true }
        val to = at ?: twins.lastOrNull()
        return to to twins.filter { it != to }.asReversed()
    }
    protected fun putLine(at: Int?, line: String) {
        val (to, gone) = spot(at, line)
        if (to == null) addLine(line) else setLine(to, line)
        gone.forEach(::removeLine)
    }
    /** Какими станут строки, если записать [line] на место [at], см. [putLine]; [line] null - строку удалить. Сам список прежний. */
    private fun edited(at: Int?, line: String?): List<String> = sheet.rows.lines.toMutableList().apply {
        if (line == null) { removeAt(at!!); return@apply }
        val (to, gone) = spot(at, line)
        if (to == null) add(line) else set(to, line)
        gone.forEach { removeAt(it) }
    }
    @VisibleForTesting internal var changes: ChangesDialog? = null; private set
    /** Кнопки "Что изменится" в окне правки [box] строки [at] (null - новая). [line] - строка из полей окна,
     * [ok] - кнопка "Сохранить" этого окна, [close] - закрыть его. */
    protected fun showsChanges(box: View, at: Int?, line: () -> String, ok: () -> Button?, close: () -> Unit) {
        fun show(button: Int, new: List<String>, save: () -> Unit) { changes = ChangesDialog(requireContext(), kind, Dicts.name(file), button, { new.joinToString("\n") }, save = save) }
        val was = at?.let(::line)
        /** [f] - с тем, где эта строка теперь. */
        fun here(f: (Int?) -> Unit) { if (at == null) { ready(); f(null) } else place(at, was!!)?.let(f) }
        box.findViewById<View>(R.id.changes).setOnClickListener { here { i -> show(R.string.save, edited(i, line())) { ok()?.performClick() } } }
        if (at != null) box.findViewById<View>(R.id.changesWithout).run { visibility = View.VISIBLE; setOnClickListener { here { i -> show(R.string.delete, edited(i, null)) { close(); deleteLine(at, was!!) } } } }
    }

    /** Пересчитать видимый список после изменения строк или фильтра. */
    protected fun refresh() {
        if (view == null) return
        find?.drop()
        val rows = sheet.rows
        val query = filterField.text?.toString()?.trim().orEmpty()
        if (query.isEmpty()) return show(Found(rows, rows.order, emptyList()))
        val scope = scope()
        val name = Dicts.name(file)
        val files = prefs.dictFiles(kind).map { Dicts.name(it) to it }.filter { (n, _) -> n != name && scope.covers(n) }
        val others = others
        // сотня тысяч строк на каждую букву: пока ищет, на экране прежнее, а ответ на прежние буквы не покажется (drop)
        Later(Later.FIND, { main.post(it) }, {
            Found(rows, if (scope == Dicts.Scope.CURRENT || scope.covers(name)) rows.order.filter { matches(rows.parsed[it]!!, query) } else emptyList(),
                files.flatMap { (n, f) ->
                    others.getOrPut(n) { f.readLines().mapNotNull { parseLine(it) }.let { if (sorted) Dicts.sorted(it, ::sortKey) else it } }
                        .filter { matches(it, query) }.map { n to it }
                })
        }) { r -> if (view != null) r.fold(::show) { snack(resources.errorText(it)) } }.also { find = it }.now(DictSheet.SOON)
    }
    private fun show(f: Found) {
        found = f
        val empty = rowCount == 0
        if (empty && !sheet.loading) {
            val none = lineCount > 0 && !filterField.text.isNullOrBlank(); val say = if (none) getString(R.string.library_not_found) else hint
            emptyView.accessibilityLiveRegion = if (none) View.ACCESSIBILITY_LIVE_REGION_POLITE else View.ACCESSIBILITY_LIVE_REGION_NONE
            if (emptyView.text.toString() != say.toString()) emptyView.text = say
        }
        emptyView.visibility = if (empty) View.VISIBLE else View.GONE
        recycler.visibility = if (empty) View.GONE else View.VISIBLE
        recycler.adapter?.notifyDataSetChanged()
        back?.invoke(); back = null
    }

    /** «Проверить»: то же окно, что раздел «Проверка» на «Голосе», — послушать и разобрать фразу
     * со словом из списка, не уходя с вкладки. Правки уже на диске (persist после каждой). */
    private fun showCheckDialog() {
        val ctx = requireContext()
        val box = LayoutInflater.from(ctx).inflate(R.layout.preview_box, null)
        val pad = (12 * resources.displayMetrics.density).toInt(); box.setPadding(pad, pad, pad, 0)
        val field = box.findViewById<TextInputEditText>(R.id.previewText).apply { setText(prefs.dictPreviewText) }
        box.findViewById<TextInputLayout>(R.id.previewBox).hint = getString(R.string.replace_sample)   // короче: в окне при крупном шрифте прежняя подсказка обрезалась
        // пустое поле — ничего: подставлять пример, как на «Голосе», здесь сбивает с толку
        fun text() = field.text.toString().also { prefs.dictPreviewText = it }.takeIf { it.isNotBlank() }
        box.findViewById<LinearLayout>(R.id.previewButtons).stackIfTight()
        box.findViewById<Button>(R.id.preview).setOnClickListener { btn -> text()?.let { (activity as SettingsActivity).preview(btn, it) } }
        box.findViewById<Button>(R.id.analyze).setOnClickListener { text()?.let { (activity as SettingsActivity).analyze(it) } }
        MaterialAlertDialogBuilder(ctx).setTitle(R.string.check).setView(NestedScrollView(ctx).apply { addView(box) }).setPositiveButton(R.string.close, null).show()
    }

    /** TalkBack: подпись двойного тапа («Изменить» / «Открыть в своём списке») и действие смахивания
     * («Удалить», в системном «Отключить», в удалённых «Вернуть») в меню действий — свайп незрячему
     * недоступен, его забирает TalkBack. [list] — строка другого списка. */
    protected fun rowActions(row: View, list: String?, position: Int) {
        row.clearActions()
        if (list != null) { row.clickLabel(getString(R.string.open_in_list)); return }
        val name = Dicts.name(file)
        // у списка только для чтения тап ничего не делает: «Изменить» от строки своего списка не оставляем
        row.clickLabel(if (Dicts.isSystem(name)) null else getString(R.string.edit))
        // у системного пака строки не убираются: список выключается целиком, слово правится в своём списке
        if (Dicts.packLang(name) == null) row.action(getString(swipeLabel(name))) { row(position)?.let { (i, line) -> deleteLine(i, line) } }
    }

    private fun swipeLabel(name: String) = when (name) { Dicts.SYSTEM -> R.string.system_disable; Dicts.REMOVED -> R.string.system_restore; else -> R.string.delete }

    /** Убирает строку из открытого списка и даёт «Отменить» в снекбаре. Из системного строка уходит
     * в «Системный удалённые», из удалённых — обратно в системный. [shown] - где она была, когда ее показали. */
    protected fun deleteLine(shown: Int, removed: String) {
        val name = Dicts.name(file)
        val root = requireContext().filesDir // Undo может сработать уже без контекста
        val lineIndex = place(shown, removed) ?: return
        back = hold(); removeLine(lineIndex); refresh()
        commit { deleted(root, name, lineIndex, removed) }
    }

    private fun deleted(root: File, name: String, lineIndex: Int, removed: String) {
        moved(root, name, removed, away = true)
        if (view == null) return
        val host = requireActivity()
        // якорь на FAB: иначе снекбар ложится под «+», и тап по «Отменить» открывает диалог
        snack(recycler, getString(when (name) { Dicts.SYSTEM -> R.string.system_disabled; Dicts.REMOVED -> R.string.system_restored; else -> R.string.deleted }),
            6000) { // LENGTH_LONG (2,75 с) не хватает, чтобы дотянуться до «Отменить»
            setAnchorView(requireView().findViewById<View>(R.id.add))
            setAction(R.string.undo) { (alive(host) as DictListFragment? ?: this@DictListFragment).putBack(host, root, name, lineIndex, removed) }
            patient()
        }
    }

    /** «Отменить» удаление строки [line]: она снова в списке [name], откуда ее убрали, хотя за это время могли открыть другой список и уйти со вкладки. */
    private fun putBack(host: FragmentActivity, root: File, name: String, at: Int, line: String) {
        fun say(text: Int) = snack(host.findViewById(R.id.root), host.getString(text))
        if (!Dicts.file(root, kind, name).exists()) { say(R.string.dict_gone); return }   // переименовали или удалили
        if (view == null) {
            try { if (name != Dicts.SYSTEM) Dicts.insertLine(root, kind, name, at, line) } catch (e: IOException) { say(R.string.err_write_file); return }
            return moved(root, name, line, away = false)
        }
        if (Dicts.name(file) != name) { prefs.setCurrent(kind, name); loadLines() }
        sheet.loaded()
        sheet.edit { insert(at.coerceAtMost(lines.size), line) }; refresh()
        commit { moved(root, name, line, away = false) }
    }

    /** Вторая половина переноса между системным и удалёнными: [away] — строку [line] только что убрали
     * из списка [name], иначе вернули в него. Прочие списки — просто удаление, делать нечего. */
    private fun moved(root: File, name: String, line: String, away: Boolean) {
        if (name != Dicts.SYSTEM && name != Dicts.REMOVED) return
        if (name == Dicts.SYSTEM) {
            try { if (away) Dicts.addRemoved(root, kind, line) else Dicts.dropRemoved(root, kind, line) }
            catch (e: IOException) { if (view != null) snack(getString(R.string.dict_not_saved)); return }
            forget(Dicts.REMOVED); refresh()
        }
        // Системный.txt — всегда полная копия минус удалённые, из строк вкладки он не пишется (см. loadLines).
        // Пересборка читает 4 МБ у ударений — не в UI-потоке.
        Thread {
            val done = try { Dicts.rebuildSystem(root, kind); true } catch (e: IOException) { false }   // ему нужно место еще на одну копию
            main.post {
                if (!done && view != null) snack(getString(R.string.dict_not_saved))
                forget(Dicts.SYSTEM)
                if (view == null) return@post
                // открыт системный: после его же свайпа строки уже такие, как на диске; иначе перечитать
                if (Dicts.name(file) == Dicts.SYSTEM) { if (name == Dicts.SYSTEM) sheet.accept() else loadLines() } else refresh()
                warm()
            }
        }.start()
    }

    private fun snack(text: String) {
        val v = view ?: return
        snack(v, text) { setAnchorView(v.findViewById<View>(R.id.add)) }
    }

    private var warmLater = false
    /** Прогрев кэша словарей в фоне; индикатор показывается, только если не уложились в 150 мс. */
    private fun warm() {
        warmLater = sheet.loading; if (warmLater) return   // сначала список на экран: разбирать два сразу телефону дольше
        val v = view ?: return
        val row = v.findViewById<View>(R.id.cacheRow)
        val bar = v.findViewById<LinearProgressIndicator>(R.id.cacheBar)
        val text = v.findViewById<TextView>(R.id.cacheText)
        val handler = Handler(Looper.getMainLooper())
        val show = Runnable { row.visibility = View.VISIBLE }
        handler.postDelayed(show, 150)
        // снимок языка голоса, которым читает сервис (пустой или удалённый голос — по умолчанию): у белорусского свой,
        // без системных списков
        val packs = Packs.installed(v.context.filesDir)
        val lang = Speaker.currentName(prefs.voice, SileroModels.speakers(v.context), packs)?.let { Speaker.lang(it, packs) } ?: "ru"
        DictCache.warm(prefs.langDictFiles(kind, lang), kind,
            // фрагмент могли закрыть, пока грелось — getString без контекста упадёт
            { pct -> handler.post { if (isAdded) { bar.progress = pct; text.text = getString(R.string.dict_cache, pct) } } },
            { handler.post { handler.removeCallbacks(show); row.visibility = View.GONE } },
            if (kind == Dicts.Kind.REPLACE) prefs.langDictFiles(Dicts.Kind.STRESS, lang) else emptyList(), lang,
            File(v.context.cacheDir, if (kind == Dicts.Kind.STRESS) DictCache.diskName(lang) else DictCache.replaceName(lang)), prefs.build,
            // свои ударения отменяют строки системных замен (DictCache.keeps): без этого замены после правки ударений разбирала бы первая фраза
            if (kind == Dicts.Kind.STRESS) {{ prefs.replacements(lang) }} else {{}})
    }

    // ---- меню списка ----
    private fun showMenu(anchor: View) {
        val name = Dicts.name(file)
        val popup = PopupMenu(UiLook.menu(requireContext()), anchor)
        popup.inflate(R.menu.dict_list)
        popup.menu.findItem(R.id.dict_delete).isEnabled = prefs.dictFiles(kind).size > 1 && !readOnly
        popup.menu.findItem(R.id.dict_rename).isEnabled = !readOnly
        popup.menu.findItem(R.id.dict_repeats).isEnabled = !readOnly
        val recent = Dicts.recent(requireContext().filesDir, kind)
        popup.menu.findItem(R.id.dict_recent).isEnabled = recent.isNotEmpty()
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.dict_recent -> MaterialAlertDialogBuilder(requireContext()).setTitle(R.string.dict_recent)
                    .setItems(recent.map { "${it.key}, ${requireContext().dictLabel(it.list)}" }.toTypedArray()) { _, i -> openRecent(recent[i]) }
                    .setNegativeButton(R.string.close, null).show()
                R.id.dict_repeats -> if (persist()) repeats = RepeatsDialog(requireContext(), kind, name, ::openKey, ::clean)
                // список под открытым окном могли сменить (дочитался импорт): правится тот, о котором спросили, [name], а не нынешний
                R.id.dict_new -> nameDialog(R.string.dict_new, "") { newName ->
                    Dicts.file(requireContext().filesDir, kind, newName).createNewFile()   // импорт мог занять имя: его строки целы
                    prefs.setCurrent(kind, newName); loadLines()
                }
                R.id.dict_rename -> nameDialog(R.string.dict_rename, requireContext().dictLabel(name)) { newName ->
                    val to = Dicts.file(requireContext().filesDir, kind, newName)
                    val fixes = prefs.fixDict(kind) == name   // и когда записан другой, но его уже нет
                    if (persist() && synchronized(Dicts.writing) { !to.exists() && Dicts.file(requireContext().filesDir, kind, name).renameTo(to) }) {
                        Profiles(requireContext()).everywhere { ProfileData.renamed(it, kind, name, newName) }
                        if (fixes) prefs.setFixDict(kind, newName)
                        Dicts.renamed(requireContext().filesDir, kind, name, newName)
                        prefs.setCurrent(kind, newName); loadLines(); warm()
                    }
                }
                R.id.dict_delete -> {
                    sheet.loaded(); val count = sheet.rows.order.size
                    MaterialAlertDialogBuilder(requireContext())
                        .setTitle(R.string.dict_delete_title)
                        .setMessage(getString(R.string.dict_delete_confirm, requireContext().dictLabel(name), count))
                        .setPositiveButton(R.string.delete) { _, _ ->
                            if (Dicts.name(prefs.current(kind)) == name) prefs.setCurrent(kind, Dicts.MAIN)
                            Dicts.file(requireContext().filesDir, kind, name).delete()
                            Profiles(requireContext()).everywhere { ProfileData.off(it, kind) { l -> l - name } }
                            loadLines(); warm()
                        }
                        .setNegativeButton(R.string.cancel, null).show()
                }
                R.id.dict_import -> requireView().picks { importLauncher.launch(arrayOf("text/*", "*/*")) }
                R.id.dict_export -> { persist(); launchExport(file, Export.PLAIN) }
                R.id.dict_export_demagog -> { persist(); launchExport(file, Export.DEMAGOG) }
            }
            true
        }
        popup.show()
    }

    /** Диалог имени списка для «новый»/«переименовать»: проверка допустимости и занятости на лету. */
    private fun nameDialog(titleRes: Int, initial: String, onOk: (String) -> Unit) {
        val ctx = requireContext()
        val layout = FieldBox(ctx, null, com.google.android.material.R.attr.textInputOutlinedStyle).apply {
            hint = getString(R.string.dict_name_hint)
            val pad = (12 * resources.displayMetrics.density).toInt(); setPadding(pad, pad / 2, pad, 0)
        }
        val field = TextInputEditText(layout.context).apply { setText(initial); setSelection(initial.length) }
        layout.addView(field)
        var posButton: Button? = null
        fun validate() {
            val name = field.text.toString().trim()
            layout.error = when {
                name.isEmpty() -> null
                !Dicts.validName(name) -> getString(R.string.dict_name_bad)
                // имена системных заняты всегда: «Системный удалённые» появляется только после первого смахивания
                name != initial && (Dicts.isSystem(name) || name == ctx.dictLabel(Dicts.SYSTEM) || name == ctx.dictLabel(Dicts.REMOVED) || Dicts.file(ctx.filesDir, kind, name).exists() ||
                    prefs.dictFiles(kind).any { ctx.dictLabel(Dicts.name(it)) == name }) -> getString(R.string.dict_name_taken)
                else -> null
            }
            posButton?.isEnabled = name.isNotEmpty() && name != initial && layout.error == null
        }
        field.doAfterTextChanged { validate() }
        val dialog = MaterialAlertDialogBuilder(ctx).setTitle(titleRes).setView(layout)
            .setPositiveButton(R.string.save) { _, _ -> onOk(field.text.toString().trim()) }
            .setNegativeButton(R.string.cancel, null).create()
        dialog.setOnShowListener { posButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE); validate() }
        field.submits { posButton }
        dialog.show()
    }

    /** Прочитанный файл списка: что из него выйдет на каждой вкладке. */
    private class Incoming(val name: String, val text: String, val previews: Map<Dicts.Kind, DictPreview>)

    /** Импорт файла списка: кодировка по содержимому (UTF-8, иначе cp1251 Демагога), имя - из имени файла. Файл читается и считается
     * в фоне, до согласия в [ask] ничего не записано. */
    @VisibleForTesting internal fun importFrom(uri: Uri) {
        val v = view ?: return; val ctx = v.context.applicationContext; val byDefault = getString(R.string.dict_import_default)
        val wait = snack(v, getString(R.string.dict_import_wait), Snackbar.LENGTH_INDEFINITE) { setAnchorView(v.findViewById<View>(R.id.add)) }
        val handler = Handler(Looper.getMainLooper())
        Thread {
            val got = runCatching {
                val text = Dicts.decode(ctx.contentResolver.openInputStream(uri)?.use(DictImport::read) ?: throw UserError("файл не открылся", R.string.err_open_file))
                val display = AccentBatch.name(ctx, uri) ?: byDefault
                Incoming(display.substringBeforeLast('.').trim().take(60).ifEmpty { byDefault }.replace('/', ' ').replace('\\', ' '), text,
                    Dicts.Kind.values().associateWith { DictImport.preview(text, it) })
            }
            handler.post { wait.dismiss(); if (view != null) got.fold({ ask(it, kind) }) { snack(resources.errorText(it)) } }
        }.start()
    }

    private fun tabName(k: Dicts.Kind) = getString(if (k == Dicts.Kind.STRESS) R.string.tab_stress else R.string.tab_replace)

    /** Показать, что понято как список [to], и спросить. Другой вкладке подошло бы больше строк - предложить ее, решает человек. */
    private fun ask(f: Incoming, to: Dicts.Kind) {
        val p = f.previews.getValue(to); val other = f.previews.values.first { it.kind != to }
        val text = StringBuilder(getString(R.string.dict_import_counts, tabName(to), p.good, p.off, p.bad))
        if (p.first.isNotEmpty()) text.append("\n\n").append(getString(R.string.dict_import_bad)).append(p.first.joinToString("") { (n, l) -> "\n$n: $l" }).append("\n\n").append(getString(R.string.dict_import_bad_stay))
        val ctx = requireContext(); val own = prefs.dictFiles(to).map { Dicts.name(it) }.filterNot(Dicts::isSystem)
        var into = 0
        val b = MaterialAlertDialogBuilder(ctx).setTitle(f.name)
            .setPositiveButton(R.string.dict_import_add) { _, _ -> if (into == 0) add(f, to) else compare(f, to, own[into - 1]) }.setNegativeButton(R.string.cancel, null)
        if (other.fits > p.fits) {
            text.append("\n\n").append(getString(R.string.dict_import_better, tabName(other.kind), other.fits))
            b.setNeutralButton(getString(R.string.dict_import_other, tabName(other.kind))) { _, _ -> ask(f, other.kind) }
        }
        b.setView(ctx.choices(text, listOf(getString(R.string.dict_import_apart)) + own.map { getString(R.string.dict_import_into, ctx.dictLabel(it)) }) { into = it }).show()
    }

    /** Работа [work] в фоне: строк бывает сто тысяч. Дольше мига - под неотменяемым окном: окно правки или удаления, открытое тем временем,
     * осталось бы над другим списком. */
    private fun <T> behind(work: () -> T, then: (Result<T>) -> Unit) {
        var wait: AlertDialog? = null
        val job = Later(Later.FIND, { main.post(it) }, work) { if (view != null) wait?.dismiss(); then(it) }
        if (!job.now(DictSheet.SOON_LOAD)) wait = MaterialAlertDialogBuilder(requireContext()).setMessage(R.string.dict_import_wait).setCancelable(false).show()
    }

    /** Сверить файл со своим списком [name] и спросить, чье чтение оставить там, где они расходятся. */
    private fun compare(f: Incoming, to: Dicts.Kind, name: String) {
        val root = requireContext().applicationContext.filesDir
        if (to == kind && !persist()) return   // правка, которая еще пишется, должна попасть в сверку
        behind({ Dicts.file(root, to, name).readText().let { it to DictImport.merge(it, f.text, to) } }) { got ->
            val ctx = context ?: return@behind; if (view == null) return@behind
            val (was, m) = got.getOrElse { snack(resources.errorText(it)); return@behind }
            val text = StringBuilder(getString(R.string.dict_merge_counts, m.add.size, m.same, m.rivals.size))
            if (m.bad > 0) text.append('\n').append(getString(R.string.dict_merge_bad, m.bad))
            val b = MaterialAlertDialogBuilder(ctx).setTitle(getString(R.string.dict_import_into, ctx.dictLabel(name)))
            if (m.add.isEmpty() && m.rivals.isEmpty()) { b.setMessage(text.append("\n\n").append(getString(R.string.dict_merge_nothing))).setPositiveButton(android.R.string.ok, null).show(); return@behind }
            var way = 0
            fun put(take: Set<Int>) = merged(to, name, was, m, take)
            b.setView(ctx.choices(text, if (m.rivals.isEmpty()) emptyList() else listOf(R.string.dict_merge_mine, R.string.dict_merge_file, R.string.dict_merge_each).map(::getString)) { way = it })
                .setPositiveButton(R.string.dict_import_add) { _, _ -> when (way) { 0 -> put(emptySet()); 1 -> put(m.rivals.indices.toSet()); else -> each(to, m, ::put) } }
                .setNegativeButton(R.string.cancel, null).show()
        }
    }

    /** Расхождения списком: отмеченные читать, как в файле. */
    private fun each(to: Dicts.Kind, m: DictMerge, put: (Set<Int>) -> Unit) {
        val ctx = requireContext(); val on = BooleanArray(m.rivals.size)
        fun said(l: String) = ctx.rowText(to, l.removePrefix(Dicts.OFF)).let { if (l.startsWith(Dicts.OFF)) getString(R.string.dict_off_suffix, it) else it }
        MaterialAlertDialogBuilder(ctx).setTitle(R.string.dict_merge_each_title)
            .setMultiChoiceItems(m.rivals.map { getString(R.string.dict_merge_row, said(it.mine), said(it.file)) }.toTypedArray(), on) { _, i, yes -> on[i] = yes }
            .setPositiveButton(R.string.dict_import_add) { _, _ -> put(on.indices.filterTo(HashSet()) { on[it] }) }.setNegativeButton(R.string.cancel, null).show()
    }

    /** Записать список [name] вместе с файлом и открыть его. */
    private fun merged(to: Dicts.Kind, name: String, was: String, m: DictMerge, take: Set<Int>) {
        val root = requireContext().applicationContext.filesDir; val host = requireActivity()
        if (m.add.isEmpty() && take.isEmpty()) return snack(getString(R.string.dict_merge_nothing))
        behind({ m.text(was, take).also { if (!Dicts.swap(root, to, name, was, it)) throw UserError("список изменили", R.string.dict_changed) } }) { got ->
            val now = got.getOrElse { if (view != null) { loadLines(); snack(resources.errorText(it)) }; return@behind }
            prefs.setCurrent(to, name)
            if (view == null) return@behind
            if (to == kind) { loadLines(); warm() }
            snack(requireView(), getString(R.string.dict_merged, host.dictLabel(name), m.add.size, take.size), 10_000) {
                setTextMaxLines(5)
                if (to == kind) setAnchorView(requireView().findViewById<View>(R.id.add))
                setAction(R.string.undo) {
                    val back = runCatching { Dicts.swap(root, to, name, now, was) }
                    host.supportFragmentManager.fragments.filterIsInstance<DictListFragment>().firstOrNull { it.kind == to && it.view != null }?.run { loadLines(); warm(); back.fold({ if (!it) snack(getString(R.string.dict_changed)) }, { snack(resources.errorText(it)) }) }
                }
                patient()
            }
            if (to != kind) (host as SettingsActivity).openDicts(to)
        }
    }

    /** Записать новым списком [to]: занятое имя получает " (2)", список становится текущим. */
    private fun add(f: Incoming, to: Dicts.Kind) {
        val root = requireContext().applicationContext.filesDir
        behind({
            val body = DictImport.written(f.text, to)
            synchronized(Dicts.writing) { Dicts.freeName(root, to, f.name).also { Dicts.replace(Dicts.file(root, to, it), body) } }
        }) { written ->
            try {
                val name = written.getOrThrow()
                prefs.setCurrent(to, name)
                if (view == null) return@behind   // со вкладки ушли: список записан и уже выбран
                if (to == kind) { loadLines(); warm(); snack(getString(R.string.dict_imported, name)) }
                else { snack(requireView(), getString(R.string.dict_imported, name)); (activity as SettingsActivity).openDicts(to) }
            } catch (e: Throwable) { if (view != null) snack(resources.errorText(e)) }
        }
    }

    private fun attachSwipeToDelete() {
        // Список живёт внутри ViewPager2: горизонтальный жест иначе то удаляет, то листает
        // вкладки. Над списком касание целиком наше; вкладки переключаются по тапу.
        recycler.addOnItemTouchListener(object : RecyclerView.SimpleOnItemTouchListener() {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                if (e.actionMasked == MotionEvent.ACTION_DOWN) rv.parent.requestDisallowInterceptTouchEvent(true)
                return false
            }
        })
        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(0, ItemTouchHelper.LEFT or ItemTouchHelper.RIGHT) {
            override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder) = false
            override fun getSwipeDirs(rv: RecyclerView, vh: RecyclerView.ViewHolder) =
                if (row(vh.bindingAdapterPosition) == null || Dicts.packLang(Dicts.name(file)) != null) 0 else super.getSwipeDirs(rv, vh)
            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                val (i, line) = row(vh.bindingAdapterPosition) ?: return refresh()
                deleteLine(i, line)
            }
        }).attachToRecyclerView(recycler)
    }
}

/** Вкладка «Ударения»: список слов из user_stress.txt в алфавитном порядке, диалог с чипами
 * по гласным слова и прослушиванием «как модель» / «с ударением». */
class StressFragment : DictListFragment(R.layout.fragment_dict_list) {
    override val kind = Dicts.Kind.STRESS
    override val emptyHintRes = R.string.stress_empty_hint
    override val addLabelRes = R.string.add_stress
    override val helpRes = R.string.stress_help
    override val helpTitleRes = R.string.tab_stress
    override val sorted = true

    override fun parseLine(line: String) = DictLines.parseStress(line)
    @Suppress("UNCHECKED_CAST")
    private fun parsed(index: Int) = parsedAny(index) as Pair<String, String>?
    @Suppress("UNCHECKED_CAST")
    private fun pair(parsed: Any) = parsed as Pair<String, String>
    override fun sortKey(parsed: Any) = pair(parsed).first
    override fun matches(parsed: Any, query: String) = pair(parsed).first.contains(query, ignoreCase = true)

    override fun createAdapter(): RecyclerView.Adapter<*> = Adapter()

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val word: TextView = v.findViewById(R.id.word)
            val play: ImageButton = v.findViewById(R.id.play)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_stress, parent, false))

        override fun getItemCount() = rowCount

        override fun onBindViewHolder(holder: VH, position: Int) {
            val (list, p) = item(position)
            val (_, variant) = pair(p)
            holder.word.text = labeled(DictLines.accentDisplay(variant), list, holder.word)
            holder.itemView.setOnClickListener { if (list != null) openIn(list, p) else openRow(position) }
            holder.play.setOnClickListener { btn -> (activity as SettingsActivity).preview(btn, variant) }
            holder.play.contentDescription = getString(R.string.preview_word, DictLines.accentDisplay(variant))
            rowActions(holder.itemView, list, position)
        }
    }

    override fun same(a: Any, b: Any) = pair(a).first.equals(pair(b).first, ignoreCase = true)

    override fun showDialog(editIndex: Int?) {
        val ctx = requireContext()
        val was = editIndex?.let(::line)
        val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_stress, null)
        val wordField = view.findViewById<TextInputEditText>(R.id.word)
        // пробелы ломают индексацию гласных/чипов (rebuildChips строит их по live-тексту, а
        // formatStress получил бы уже обрезанный trim()-ом текст с другими индексами) — проще
        // не пускать их в поле вообще, слову с ударением фразы всё равно не место
        // null = «не менять»: иначе теряется composing-спан IME и буквы дублируются при наборе
        wordField.filters = arrayOf(InputFilter { s, _, _, _, _, _ -> if (s.any { it.isWhitespace() }) s.filter { !it.isWhitespace() } else null })
        val chips = view.findViewById<ChipGroup>(R.id.chips)
        var pendingSelect: Int? = null
        var posButton: Button? = null

        fun selectedPos(): Int? = chips.checkedChipId.takeIf { it != View.NO_ID }
            ?.let { chips.findViewById<Chip>(it)?.tag as? Int }

        fun updateSaveEnabled() {
            val ok = wordField.text?.isNotBlank() == true && selectedPos() != null
            posButton?.isEnabled = ok; view.findViewById<View>(R.id.changes).isEnabled = ok
        }

        fun rebuildChips(selectPos: Int?) {
            chips.removeAllViews()
            val word = wordField.text.toString()
            for (pos in DictLines.vowelPositions(word)) {
                val chip = LayoutInflater.from(ctx).inflate(R.layout.item_chip, chips, false) as Chip
                // у всех чипов из item_chip.xml один и тот же android:id — ChipGroup.checkedChipId
                // различает их только по id, назначаем каждому свой
                chip.id = View.generateViewId()
                chip.showStress(word, pos)
                chip.tag = pos
                chip.setOnCheckedChangeListener { _, _ -> updateSaveEnabled() }
                chips.addView(chip)
            }
            val autoSelect = selectPos ?: DictLines.vowelPositions(word).singleOrNull()
            autoSelect?.let { p ->
                (0 until chips.childCount).map { chips.getChildAt(it) as Chip }.firstOrNull { it.tag == p }?.isChecked = true
            }
            updateSaveEnabled()
        }

        wordField.doAfterTextChanged {
            val raw = it?.toString().orEmpty()
            val plusIdx = raw.indexOf('+')
            if (plusIdx >= 0) {
                // ударение вставили из буфера прямо в поле — убираем «+», выбираем чип вместо него
                pendingSelect = plusIdx
                wordField.setText(raw.removeRange(plusIdx, plusIdx + 1))
                wordField.setSelection(wordField.text?.length ?: 0)
            } else {
                rebuildChips(pendingSelect)
                pendingSelect = null
            }
        }

        // до заполнения: однострочность в новых Android заново кладет текст в поле, и отмеченная гласная сбросилась бы
        wordField.submits { posButton }
        editIndex?.let { i ->
            val (w, variant) = parsed(i)!!
            pendingSelect = variant.indexOf('+').takeIf { it >= 0 }
            wordField.setText(w)
        }

        // «Как читает модель» слушает слово без пользовательского словаря (иначе при
        // редактировании уже существующего слова «до» не услышать — оно им же и переопределено).
        // «С ударением» — то же самое явное ударение, что уйдёт в файл: тоже без словаря,
        // иначе Stress.userDictPass молча заменит его на старый вариант из файла.
        val nodict = Bundle().apply { putString("ruvoice.nodict", "1") }
        view.findViewById<Button>(R.id.listenModel).setOnClickListener { btn ->
            val word = wordField.text.toString()
            if (word.isNotBlank()) (activity as SettingsActivity).preview(btn, word, nodict)
        }
        view.findViewById<Button>(R.id.listenStressed).setOnClickListener { btn ->
            val word = wordField.text.toString()
            val pos = selectedPos()
            if (word.isNotBlank() && pos != null) {
                (activity as SettingsActivity).preview(btn, word.substring(0, pos) + "+" + word.substring(pos), nodict)
            }
        }

        (view.findViewById<View>(R.id.listenModel).parent as LinearLayout).stackIfTight()
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(if (editIndex == null) R.string.add_stress else R.string.edit_stress)
            .setView(view)
            .setPositiveButton(R.string.save) { _, _ ->
                val word = wordField.text.toString().trim()
                val pos = selectedPos()
                if (word.isNotBlank() && pos != null) {
                    val line = DictLines.formatStress(word, pos, was)
                    putLine(if (was == null) null.also { ready() } else place(editIndex!!, was) ?: return@setPositiveButton, line)
                    saveLine(line, was)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .apply { if (was != null) setNeutralButton(R.string.delete) { _, _ -> deleteLine(editIndex!!, was) } }
            .create()
        dialog.setOnShowListener {
            posButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            updateSaveEnabled()
        }
        showsChanges(view, editIndex, { DictLines.formatStress(wordField.text.toString().trim(), selectedPos()!!, was) }, { posButton }, dialog::dismiss)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)   // иначе клавиатура закрывает "Сохранить"
        dialog.show()
        dialog.keepButtons()
    }
}

/** Вкладка «Замены»: список правил из user_replace.txt в порядке файла (порядок важен —
 * см. Replacements.parse), диалог «ключ / на что / regex» с проверкой regex на лету, полем
 * «проверить на тексте» и прослушиванием замены как есть. */
class ReplaceFragment : DictListFragment(R.layout.fragment_dict_list) {
    override val kind = Dicts.Kind.REPLACE
    override val emptyHintRes = R.string.replace_empty_hint
    override val addLabelRes = R.string.add_replace
    override val helpRes = R.string.replace_help
    override val helpTitleRes = R.string.tab_replace

    override fun parseLine(line: String) = DictLines.parseReplace(line)
    @Suppress("UNCHECKED_CAST")
    private fun parsed(index: Int) = parsedAny(index) as Triple<String, String, Boolean>?
    @Suppress("UNCHECKED_CAST")
    private fun triple(parsed: Any) = parsed as Triple<String, String, Boolean>
    override fun matches(parsed: Any, query: String): Boolean {
        val (key, value, _) = triple(parsed)
        return key.contains(query, ignoreCase = true) || value.contains(query, ignoreCase = true)
    }

    override fun same(a: Any, b: Any): Boolean {
        fun key(p: Any) = triple(p).let { (k, _, regex) -> Replacements.sameKey(if (regex) "~$k" else k) }
        return key(a) == key(b)
    }

    private fun isSkip(value: String) = value.isBlank() || value.equals("{skip}", ignoreCase = true)

    override fun createAdapter(): RecyclerView.Adapter<*> = Adapter()

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {
        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val key: TextView = v.findViewById(R.id.key)
            val regexTag: TextView = v.findViewById(R.id.regexTag)
            val value: TextView = v.findViewById(R.id.value)
            val play: ImageButton = v.findViewById(R.id.play)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_replace, parent, false))

        override fun getItemCount() = rowCount

        override fun onBindViewHolder(holder: VH, position: Int) {
            val (list, p) = item(position)
            val (key, value, isRegex) = triple(p)
            holder.key.text = labeled(key, list, holder.key)
            holder.regexTag.visibility = if (isRegex) View.VISIBLE else View.GONE
            val skip = isSkip(value)
            holder.value.text = if (skip) getString(R.string.replace_skip) else getString(R.string.replace_arrow, value)
            holder.play.visibility = if (skip) View.GONE else View.VISIBLE
            holder.key.requestLayout(); holder.value.requestLayout()   // ширина от кнопки сменилась, см. remeasure в BooksActivity
            holder.itemView.setOnClickListener { if (list != null) openIn(list, p) else openRow(position) }
            holder.play.setOnClickListener { btn -> (activity as SettingsActivity).preview(btn, value) }
            holder.play.contentDescription = getString(R.string.preview_word, value)
            // TalkBack без стрелки: «→» на слух — «стрелка вправо»
            holder.itemView.contentDescription = (if (skip) getString(R.string.replace_row_skip_desc, key) else getString(R.string.replace_row_desc, key, value)) +
                (if (isRegex) ", " + getString(R.string.regex_tag) else "") +
                (list?.let { ", " + requireContext().dictLabel(it) } ?: "")
            rowActions(holder.itemView, list, position)
        }
    }

    override fun showDialog(editIndex: Int?) {
        val ctx = requireContext()
        val was = editIndex?.let(::line)
        val view = LayoutInflater.from(ctx).inflate(R.layout.dialog_replace, null)
        val keyLayout = view.findViewById<TextInputLayout>(R.id.keyLayout)
        val keyField = view.findViewById<TextInputEditText>(R.id.key)
        val valueLayout = view.findViewById<TextInputLayout>(R.id.valueLayout)
        val valueField = view.findViewById<CursorEditText>(R.id.value)
        val stressChips = view.findViewById<ChipGroup>(R.id.stressChips)
        val stressToggle = view.findViewById<Button>(R.id.stressToggle)
        val stressHint = view.findViewById<TextView>(R.id.stressHint)
        val regexSwitch = view.findViewById<MaterialSwitch>(R.id.regex)
        val sampleLayout = view.findViewById<TextInputLayout>(R.id.sampleLayout)
        val sampleToggle = view.findViewById<Button>(R.id.sampleToggle)
        val sampleField = view.findViewById<TextInputEditText>(R.id.sample)
        val sampleResult = view.findViewById<TextView>(R.id.sampleResult)
        var posButton: Button? = null
        // «=» — разделитель «ключ = замена» в файле, в обычном ключе он сломал бы строку;
        // regex-строки делятся по « = » с пробелами, там «=» нужен для (?<=…) и (?=…)
        keyField.filters = arrayOf(InputFilter { s, _, _, _, _, _ ->
            if (!regexSwitch.isChecked && s.contains('=')) s.filter { it != '=' } else null
        })

        fun currentLine(): String {
            val key = keyField.text.toString().trim().let { if (regexSwitch.isChecked) it else it.filter { c -> c != '=' } }
            return DictLines.formatReplace(key, valueField.text.toString().trim(), regexSwitch.isChecked)
        }

        /** Ошибки regex-ключа и замены — в поля, кнопка «Сохранить» гаснет; результат применения
         * правила к тексту из поля «проверить» — под ним. */
        fun validate() {
            val key = keyField.text.toString().trim()
            val regex = regexSwitch.isChecked
            val keyErr = if (regex) Replacements.patternError(key) else null
            val valErr = if (regex && keyErr == null) Replacements.replacementError(key, valueField.text.toString().trim())?.let { e ->
                when (e.kind) {
                    Replacements.Companion.ValueErrorKind.TRAILING_BACKSLASH -> getString(R.string.regex_trailing_backslash)
                    Replacements.Companion.ValueErrorKind.LONE_DOLLAR -> getString(R.string.regex_lone_dollar)
                    Replacements.Companion.ValueErrorKind.NO_GROUP -> getString(R.string.regex_no_group, e.group, e.groups)
                }
            } else null
            keyLayout.error = keyErr
            if (keyErr == null) keyLayout.helperText = if (regex) null else getString(R.string.replace_star_helper)
            view.findViewById<View>(R.id.star).visibility = if (regex) View.GONE else View.VISIBLE
            valueLayout.error = valErr
            if (valErr == null) valueLayout.helperText = getString(if (regex) R.string.replace_value_helper_regex else R.string.replace_value_helper)
            val ok = key.isNotBlank() && keyErr == null && valErr == null
            posButton?.isEnabled = ok; view.findViewById<View>(R.id.changes).isEnabled = ok
            val sampleOpen = prefs.replaceSampleOpen
            sampleToggle.setText(if (sampleOpen) R.string.replace_sample_open else R.string.replace_sample_closed)
            sampleToggle.say(getString(if (sampleOpen) R.string.state_expanded else R.string.state_collapsed))
            sampleToggle.contentDescription = sampleToggle.text.trimEnd('▾', '▴', ' ') // треугольник — это состояние, оно уже словами
            sampleLayout.visibility = if (sampleOpen) View.VISIBLE else View.GONE
            val sample = if (sampleOpen) sampleField.text.toString() else ""
            val applied = if (ok && sample.isNotBlank()) Replacements.parse(listOf(currentLine())).apply(sample) else null
            sampleResult.text = applied?.let { getString(R.string.replace_arrow, it) }.orEmpty()
            // TalkBack читает сам (live region), без «стрелки вправо»
            sampleResult.contentDescription = applied?.let { getString(R.string.replace_result, it) }
            sampleResult.visibility = if (sampleResult.text.isEmpty()) View.GONE else View.VISIBLE
        }

        /** Спойлер «Ударение»: чипы по гласным слова под курсором; тап переставляет «+» в этом
         * слове, повторный тап по отмеченному чипу снимает ударение. */
        var rebuilding = false
        fun rebuildStressChips() {
            if (rebuilding) return
            val open = prefs.replaceStressOpen
            stressToggle.setText(if (open) R.string.replace_stress_open else R.string.replace_stress_closed)
            stressToggle.say(getString(if (open) R.string.state_expanded else R.string.state_collapsed))
            stressToggle.contentDescription = stressToggle.text.trimEnd('▾', '▴', ' ') // треугольник — это состояние, оно уже словами
            // пустое «На что» и ключ-слово (не regex): чипы по ключу, тап заполняет замену им же
            // с ударением — «замок = з+амок» без перепечатывания слова
            val fromKey = valueField.text.isNullOrBlank() && !regexSwitch.isChecked
            val text = if (fromKey) keyField.text.toString().trim() else valueField.text.toString()
            val range = if (fromKey) DictLines.wordRangeAt(text, 0)?.takeIf { it == text.indices } else DictLines.wordRangeAt(text, valueField.selectionStart)
            val bare = range?.let { text.substring(it).replace("+", "") }.orEmpty()
            stressChips.visibility = if (open && bare.isNotEmpty()) View.VISIBLE else View.GONE
            stressHint.visibility = if (open && bare.isEmpty()) View.VISIBLE else View.GONE
            stressChips.showWord(text, range.takeIf { open }) { t, at ->
                rebuilding = true; valueField.setText(t); valueField.setSelection(at); rebuilding = false
                rebuildStressChips()
            }
        }
        // слово, замененное в ключе целиком, уходит и из замены: иначе вместо любого слова читалось бы оно
        view.findViewById<Button>(R.id.star).setOnClickListener {
            val f = if (valueField.hasFocus()) valueField else keyField
            val old = f.text.toString()
            val (t, at, word) = DictLines.star(old, minOf(f.selectionStart, f.selectionEnd).coerceAtLeast(0), maxOf(f.selectionStart, f.selectionEnd).coerceAtLeast(0))
            f.setText(t); f.setSelection(at)
            if (f === keyField && word != null) valueField.setText(DictLines.starWord(valueField.text.toString(), old, at - 1, word))
        }
        valueField.onCursorMoved = { rebuildStressChips() }
        stressToggle.setOnClickListener { prefs.replaceStressOpen = !prefs.replaceStressOpen; rebuildStressChips() }
        regexSwitch.setOnCheckedChangeListener { _, _ -> validate(); rebuildStressChips() }
        keyField.doAfterTextChanged { validate(); rebuildStressChips() }
        valueField.doAfterTextChanged { validate(); rebuildStressChips() }   // удаление вперед курсора не двигает
        sampleField.doAfterTextChanged { validate() }
        sampleToggle.setOnClickListener { prefs.replaceSampleOpen = !prefs.replaceSampleOpen; validate() }

        view.findViewById<Button>(R.id.regexHelp).setOnClickListener {
            // справка длинная — HTML из assets, сообщение диалога само прокручивается
            val html = ctx.assets.open(getString(R.string.regex_help_file)).bufferedReader().readText()
            MaterialAlertDialogBuilder(ctx).setTitle(R.string.regex_help_title)
                .setMessage(HtmlCompat.fromHtml(html, HtmlCompat.FROM_HTML_MODE_COMPACT))
                .setPositiveButton(android.R.string.ok, null).show()
        }

        val begun = seed; seed = null
        (if (editIndex != null) parsed(editIndex) else begun?.let(DictLines::parseReplace))?.let { (key, value, isRegex) ->
            regexSwitch.isChecked = isRegex
            keyField.setText(key)
            valueField.setText(value); valueField.setSelection(valueField.length())   // чипы - последнему слову, а не предлогу
        }
        validate()

        valueLayout.setEndIconOnClickListener { btn ->
            val text = valueField.text.toString()
            if (text.isNotBlank()) (activity as SettingsActivity).preview(btn, text)
        }

        listOf(stressToggle, regexSwitch).forEach { (it.parent as LinearLayout).stackIfTight() }
        val dialog = MaterialAlertDialogBuilder(ctx)
            .setTitle(if (editIndex == null) R.string.add_replace else R.string.edit_replace)
            .setView(view)
            .setPositiveButton(R.string.save) { _, _ ->
                if (keyField.text?.isNotBlank() == true) {
                    val line = currentLine()
                    putLine(if (was == null) null.also { ready() } else place(editIndex!!, was) ?: return@setPositiveButton, line)
                    saveLine(line, was)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .apply { if (was != null) setNeutralButton(R.string.delete) { _, _ -> deleteLine(editIndex!!, was) } }
            .create()
        dialog.setOnShowListener {
            posButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            validate()
        }
        showsChanges(view, editIndex, ::currentLine, { posButton }, dialog::dismiss)
        valueField.submits { posButton }
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)   // иначе клавиатура закрывает "Сохранить"
        dialog.show()
        dialog.keepButtons()
    }
}
