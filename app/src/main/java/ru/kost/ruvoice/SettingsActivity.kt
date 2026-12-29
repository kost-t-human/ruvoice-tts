package ru.kost.ruvoice

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import java.io.File
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.SpannableString
import android.text.method.LinkMovementMethod
import android.text.style.LocaleSpan
import android.text.util.Linkify
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioGroup
import android.widget.TextView
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.VisibleForTesting
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.ConfigurationCompat
import androidx.core.os.LocaleListCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.viewpager2.adapter.FragmentStateAdapter
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.color.DynamicColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import java.util.Locale
import ru.kost.ruvoice.book.BookDoc
import ru.kost.ruvoice.player.PlayerService
import ru.kost.ruvoice.reader.BooksActivity
import ru.kost.ruvoice.reader.NowReading
import ru.kost.ruvoice.reader.SettingsSearch
import ru.kost.ruvoice.reader.SoundTrial
import ru.kost.ruvoice.text.English
import ru.kost.ruvoice.text.Layers
import ru.kost.ruvoice.text.Marks
import ru.kost.ruvoice.text.Stress
import ru.kost.ruvoice.text.YoDict

/**
 * Экран настроек: тулбар с меню (экспорт/импорт настроек, «О программе»), вкладки и
 * страницы-фрагменты (см. SettingsPages.kt). Кнопки «Сохранить» нет — каждая страница
 * пишет свои поля в Prefs в onPause, то есть при уходе с вкладки и при сворачивании
 * приложения.
 */
class SettingsActivity : AppCompatActivity() {
    private val pages = listOf(
        R.string.tab_voice to { VoiceFragment() },
        R.string.tab_pauses to { PausesFragment() },
        R.string.tab_stress to { StressFragment() },
        R.string.tab_replace to { ReplaceFragment() },
        R.string.tab_audit to { AuditFragment() },
        R.string.tab_profiles to { ProfilesFragment() },
    )
    private val prefs by lazy { Prefs(this) }
    private var tts: TextToSpeech? = null
    /** Книга, из меню которой открыли "Имена из книги" ([names]); вкладка имен забирает ее себе. */
    internal var namesOf: BookDoc? = null
    internal var namesShown: Set<String>? = null
    /** Строка списка, ради которой открыли окно ([line]): ее вкладка забирает себе и открывает. */
    internal var toOpen: Pair<Dicts.Kind, String>? = null
    /** Такой строки в списке нет - открыть окно новой с ней. */
    internal val adds get() = intent.getBooleanExtra(EXTRA_ADD, false)
    /** Профиль сменили не отсюда (плитка в шторке) — поля страниц от прежнего, окно пересоздаётся. */
    private val profileWatch = ProfileWatch(this) { restartForProfile(getString(R.string.profile_switched, Profiles(this).active().name)) }

    private val exportLauncher =
        registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
            if (uri != null) exportTo(uri)
        }
    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importFrom(uri)
        }
    private val packLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> if (uri != null) installPack(uri) }

    override fun onKeyShortcut(keyCode: Int, event: KeyEvent): Boolean = ctrlF(keyCode, event) || super.onKeyShortcut(keyCode, event)

    override fun onCreate(savedInstanceState: Bundle?) {
        DynamicColors.applyToActivityIfAvailable(this)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_settings)

        // Edge-to-edge: контент отступает от системных баров и от клавиатуры, фон под
        // статус-баром — цвет окна, тулбар Material3 того же цвета, шва не видно.
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            insets
        }

        // После импорта окно создаётся заново (finish + startActivity), поэтому Snackbar
        // «Настройки импортированы» показываем здесь, а не в месте вызова. Окно, которое ждет импорта, еще живо (это второе) - дождется само.
        val going = change?.takeIf { it.window.isDestroyed }
        if (going != null) { going.window = this; going.wait = null; intent.putExtra(EXTRA_IMPORT_DONE, true); root.post { if (change === going && !isFinishing) going.wait = settingsWait() } }
        else if (intent.getBooleanExtra(EXTRA_IMPORT_DONE, false)) {
            intent.removeExtra(EXTRA_IMPORT_DONE)
            root.post { importDoneSnackbar() }
        }
        // После установки/удаления пака окно тоже создаётся заново (списки голосов — lazy в фрагментах).
        intent.getStringExtra(EXTRA_SNACK)?.let { msg -> intent.removeExtra(EXTRA_SNACK); root.post { showSnackbar(msg) } }
        if (intent.getBooleanExtra(EXTRA_SHOW_PACKS, false)) { intent.removeExtra(EXTRA_SHOW_PACKS); root.post { showPacks() } }
        // lite без пака или запрос читалки «установить данные» (INSTALL_TTS_DATA): сразу диалог паков
        if (intent.action == TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA ||
            Speaker.names(SileroModels.data(this), Packs.installed(filesDir)).isEmpty()) root.post { showPacks() }
        else Speaker.lacksRussian(SileroModels.speakers(this), Packs.installed(filesDir)).let { lacks ->
            if (lacks && !prefs.noRussianTold) root.post { showPacks() }
            if (lacks != prefs.noRussianTold) prefs.noRussianTold = lacks
        }

        // книгу взять сейчас: экран плеера закроется, и плеер на паузе ее отпустит
        if (savedInstanceState == null) intent.getStringExtra(EXTRA_LINE)?.let { toOpen = (if (intent.getIntExtra(EXTRA_TAB, 0) == TAB_STRESS) Dicts.Kind.STRESS else Dicts.Kind.REPLACE) to it }
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_NAMES, false)) PlayerService.doc?.let {
            namesOf = it; setTitle(R.string.audit_scan); findViewById<MaterialToolbar>(R.id.toolbar).setTitle(R.string.audit_scan)
        }
        if (!prefs.setupShown && namesOf == null && toOpen == null) { prefs.setupShown = true; root.post { showSetupHelp() } }

        findViewById<MaterialToolbar>(R.id.toolbar).wholeTitle()
        findViewById<MaterialToolbar>(R.id.toolbar).setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.books -> { startActivity(BooksActivity.fromSettings(this)); true }
                R.id.settings_search -> { find(); true }
                // как перед экспортом: refreshPages глушит save() старых фрагментов, правки вкладки иначе пропадут
                R.id.voice_packs -> { saveAllVisiblePages(); showPacks(); true }
                R.id.rules -> { startActivity(Intent(this, RulesActivity::class.java)); true }
                R.id.english -> { startActivity(Intent(this, RulesActivity::class.java).putExtra(RulesActivity.EXTRA_ENGLISH, true)); true }
                R.id.setup_help -> { showSetupHelp(); true }
                R.id.troubleshoot -> { startActivity(Intent(this, TroubleshootActivity::class.java)); true }
                R.id.ui_settings -> { showUiDialog(); true }
                R.id.about -> { startActivity(Intent(this, AboutActivity::class.java)); true }
                R.id.export_settings -> {
                    saveAllVisiblePages()
                    root.picks { exportLauncher.launch("ruvoice-settings.json") }
                    true
                }
                R.id.import_settings -> {
                    root.picks { importLauncher.launch(arrayOf("application/json", "text/*", "*/*")) }
                    true
                }
                else -> false
            }
        }

        val pager = findViewById<ViewPager2>(R.id.pager)
        pager.adapter = object : FragmentStateAdapter(this) {
            override fun getItemCount() = pages.size
            override fun createFragment(position: Int): Fragment = pages[position].second()
        }
        // smoothScroll = false: при плавной прокрутке к вкладке через несколько страниц
        // LinearSmoothScroller шагает по времени, а создание страниц по пути (инфлейт + load)
        // блокирует кадры — один шаг перелетал все страницы, цель успевала уйти в recycle,
        // пейджер вставал на последней вкладке с индикатором на нужной. Свайп не затронут.
        TabLayoutMediator(findViewById<TabLayout>(R.id.tabs), pager, true, false) { tab, i -> tab.setText(pages[i].first) }.attach()
        if (savedInstanceState == null) intent.getIntExtra(EXTRA_TAB, -1).takeIf { it in pages.indices }?.let { pager.setCurrentItem(it, false) }
        intent.removeExtra(EXTRA_TAB)
    }

    @VisibleForTesting internal var finding: AlertDialog? = null
    private fun find() { finding = SettingsSearch(this, EngineSearch(this).items(::goTo), R.string.es_find_hint, changes = false).dialog }
    private fun goTo(w: EngineSearch.Where) {
        if (w.menu != 0) { findViewById<MaterialToolbar>(R.id.toolbar).menu.performIdentifierAction(w.menu, 0); return }
        if (w.tab < 0) { startActivity(RulesActivity.at(this, w)); return }
        val pager = findViewById<ViewPager2>(R.id.pager); pager.setCurrentItem(w.tab, false)
        // страницу строят не сразу
        fun look(left: Int) { if (supportFragmentManager.findFragmentByTag("f${w.tab}")?.view?.takeIf { it.isLaidOut }?.let { EngineSearch.show(it, w.id, w.title) } != true && left > 0) pager.postDelayed({ look(left - 1) }, 100) }
        pager.post { look(20) }
    }

    /** Вкладка списков [kind]: она сама перечитает открытый список. */
    internal fun openDicts(kind: Dicts.Kind) = findViewById<ViewPager2>(R.id.pager).setCurrentItem(if (kind == Dicts.Kind.STRESS) TAB_STRESS else TAB_REPLACE, false)

    /** "Сейчас читается: книга" под вкладками. */
    private val now by lazy { NowReading(findViewById(R.id.nowReading)) }
    override fun onStart() { super.onStart(); now.start(); PlayerService.recheck() }
    override fun onResume() { super.onResume(); if (!intent.getBooleanExtra(EXTRA_IMPORT_DONE, false)) profileWatch.resume() }   // посреди импорта - нет, см. replacing
    override fun onPause() { profileWatch.pause(); super.onPause() }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (!hasFocus) saveFields() }
    override fun onStop() { now.stop(); PlayerService.recheck(); super.onStop() }

    /** После смены профиля: prefs другие целиком — окно заново, как после импорта, на той же вкладке. */
    fun restartForProfile(message: String) {
        // смену отсюда видит и profileWatch — второе окно не нужно
        if (isFinishing) return
        val tab = findViewById<ViewPager2>(R.id.pager).currentItem
        intent.putExtra(EXTRA_IMPORT_DONE, true)
        packsDialog?.dismiss()
        finish()
        startActivity(Intent(this, SettingsActivity::class.java).putExtra(EXTRA_SNACK, message).putExtra(EXTRA_TAB, tab))
        overridePendingTransition(0, 0)
    }

    fun snack(text: String) = showSnackbar(text)

    /** «Как включить»: путь к системному экрану синтеза речи и объяснение стандартного
     * предупреждения Android про сторонний движок. Показывается при первом запуске и из меню. */
    fun showSetupHelp() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.setup_title)
            .setMessage(R.string.setup_text)
            .setPositiveButton(R.string.setup_open) { _, _ -> openSysTtsSettings(findViewById(R.id.root)) }
            .setNegativeButton(R.string.setup_ok, null)
            .show()
    }

    /** «Язык и тема»: применяется по кнопке, не по выбору — смена языка или темы пересоздаёт окно,
     * диалог на полпути закрылся бы. Пересоздание обычное (recreate): prefs не меняются, поля страниц
     * сохраняются в onPause и загружаются заново. */
    private fun showUiDialog() {
        val v = layoutInflater.inflate(R.layout.dialog_ui, null)
        v.markHeadings()
        val langs = listOf(R.id.langSystem to "", R.id.langRu to "ru", R.id.langEn to "en", R.id.langZh to "zh")
        val themes = listOf(R.id.themeSystem to AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
            R.id.themeLight to AppCompatDelegate.MODE_NIGHT_NO, R.id.themeDark to AppCompatDelegate.MODE_NIGHT_YES)
        // название языка — с его локалью: TalkBack прочтёт «中文» китайским голосом, а не голосом системы
        for ((id, tag) in langs.drop(1)) v.findViewById<TextView>(id).let { b ->
            b.text = SpannableString(b.text).apply { setSpan(LocaleSpan(Locale.forLanguageTag(tag)), 0, length, 0) }
        }
        val lang = v.findViewById<RadioGroup>(R.id.language)
        val theme = v.findViewById<RadioGroup>(R.id.theme)
        val curLang = AppCompatDelegate.getApplicationLocales().toLanguageTags().substringBefore('-')
        lang.check(langs.firstOrNull { it.second == curLang }?.first ?: R.id.langSystem)
        theme.check(themes.firstOrNull { it.second == App.nightMode(this) }?.first ?: R.id.themeSystem)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.ui_title)
            .setView(v)
            .setPositiveButton(R.string.ui_apply) { _, _ ->
                // сначала язык: если тема пересоздаст окно раньше, смена языка до него не доходит (A32, Android 13)
                val tag = langs.first { it.first == lang.checkedRadioButtonId }.second
                if (tag != curLang) AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
                App.setNightMode(this, themes.first { it.first == theme.checkedRadioButtonId }.second)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Сохраняет поля всех сейчас созданных страниц (обычно это видимая и её соседи по
     * ViewPager2) — вызывается перед экспортом, чтобы в файл попали правки текущей вкладки,
     * которые иначе сохранились бы только в onPause при уходе со страницы. */
    fun saveAllVisiblePages() {
        supportFragmentManager.fragments.forEach { (it as? PageFragment)?.saveNow() }
    }

    /** Списки в файле настроек бывают на сотню тысяч строк: [work] в фоне, после записи правок с вкладок, [done] - с итогом на главном; ошибка, и
     * нехватка памяти тоже, - словами. Дольше мига - под неотменяемым окном: менять настройки, пока их читают или пишут, нельзя. */
    private fun <T> busy(work: () -> T, done: (T) -> Unit) {
        var wait: AlertDialog? = null
        val job = Later(Later.IO, { runOnUiThread(it) }, work) { r ->
            if (isDestroyed) return@Later
            wait?.dismiss()
            r.onSuccess(done).onFailure { showSnackbar(errorText(it)) }
        }
        if (!job.now(300)) wait = settingsWait()
    }
    private fun settingsWait() = MaterialAlertDialogBuilder(this).setMessage(R.string.settings_file_wait).setCancelable(false).show()

    @VisibleForTesting internal fun exportTo(uri: Uri) = busy({
        val json = prefs.exportJson().toByteArray()
        contentResolver.openOutputStream(uri, "wt")?.use { it.write(json) } ?: throw IllegalStateException(getString(R.string.err_write_file))
    }) { showSnackbar(getString(R.string.export_done)) }

    /** Настройки меняет [work]; потом окно заново. Пока он идет, поля страниц уже прежние: не сохранять их и смену профиля не ловить.
     * Окно за это время могли создать заново (тема, язык): ждет и заканчивает то, которое есть, [Change.window]. */
    private fun replacing(extras: Intent, work: () -> Unit) {
        val c = Change(this); change = c; val main = Handler(Looper.getMainLooper())
        intent.putExtra(EXTRA_IMPORT_DONE, true); profileWatch.pause()
        val job = Later(Later.IO, { main.post(it) }, work) { r ->
            change = null
            c.window.run { if (!isDestroyed) { c.wait?.dismiss(); restartAfterImport(r.fold({ extras }, { Intent().putExtra(EXTRA_SNACK, errorText(it)) })) } }
        }
        if (!job.now(300)) c.wait = settingsWait()
    }
    private class Change(var window: SettingsActivity) { var wait: AlertDialog? = null }

    @VisibleForTesting internal fun importFrom(uri: Uri) = busy({
        contentResolver.openInputStream(uri)?.use { it.readBytes().decodeToString() }?.let { t -> t to (runCatching { SettingsJson.parse(t).books }.getOrNull() == null) } ?: throw IllegalStateException(getString(R.string.err_open_file))
    }) { (text, noBooks) ->
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.import_title)
            // плеер в файле - с версии 1.2: о старом сказать сразу, а не когда настройки не нашлись
            .setMessage(getString(R.string.import_confirm) + if (noBooks) "\n\n" + getString(R.string.import_no_books) else "")
            .setPositiveButton(R.string.import_confirm_yes) { _, _ ->
                saveAllVisiblePages()
                replacing(Intent().putExtra(EXTRA_IMPORT_DONE, true)) {
                    // снимок для «Отменить»: настройки как были и какие словари были до импорта
                    val undo = importUndoFiles()
                    undo.first.writeText(prefs.exportJson())
                    undo.second.writeText(dictPaths().joinToString("\n"))
                    // не записалось до конца - все как было, а не половина чужого файла
                    try { prefs.importJson(text) } catch (e: Throwable) { try { undoImport() } catch (x: Throwable) { e.addSuppressed(x) }; throw e }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun dictPaths() = (prefs.dictFiles(Dicts.Kind.STRESS) + prefs.dictFiles(Dicts.Kind.REPLACE)).map { it.absolutePath }

    /** Снимок настроек до импорта и список словарей, что были тогда. */
    private fun importUndoFiles() = File(cacheDir, "import_undo.json") to File(cacheDir, "import_undo_dicts.txt")

    /** Настройки и словари - как до импорта; те, что принес он, убираются. */
    private fun undoImport() {
        val (json, dicts) = importUndoFiles()
        val keep = dicts.readText().lines().toSet()
        dictPaths().filter { it !in keep }.forEach { File(it).delete() }
        prefs.importJson(json.readText(), exact = true)
        json.delete(); dicts.delete()
    }

    /** Окно заново, а не recreate(): recreate восстанавливает состояние вьюх поверх load(), и старые
     * значения полей потом уезжают в Prefs при onPause (проверено на устройстве). Флаг на текущем
     * intent — чтобы старые фрагменты не сохранялись при finish(). */
    private fun restartAfterImport(extras: Intent) {
        intent.putExtra(EXTRA_IMPORT_DONE, true)
        finish()
        startActivity(Intent(this, SettingsActivity::class.java).putExtras(extras))
        overridePendingTransition(0, 0)
    }

    /** «Настройки импортированы» с «Отменить»: прежние настройки из снимка, словари, которые принёс
     * импорт, удаляются, перезаписанные возвращаются. */
    private fun importDoneSnackbar() {
        val (json, dicts) = importUndoFiles()
        if (!json.exists()) { showSnackbar(getString(R.string.import_done)); return }
        snack(findViewById(R.id.root), getString(R.string.import_done), 10_000) {
            setAction(R.string.undo) {
                replacing(Intent().putExtra(EXTRA_SNACK, getString(R.string.import_undone))) {
                    undoImport()
                }
            }
            addCallback(object : Snackbar.Callback() {
                override fun onDismissed(bar: Snackbar?, event: Int) {
                    if (event != DISMISS_EVENT_ACTION) { json.delete(); dicts.delete() }
                }
            })
            patient()
        }
    }

    private fun showSnackbar(text: String) { snack(findViewById(R.id.root), text) }

    // Прослушивание идёт через платформенный TextToSpeech, а не напрямую через SileroModels:
    // так проверяется тот же путь, которым звук получит читалка (наш сервис как движок).
    // Общий помощник для всех вкладок (голос, диалоги ударений и замен) — один TextToSpeech
    // на Activity вместо отдельного инстанса на фрагмент. Пока звучит, нажатая кнопка — «Стоп»
    // (не выключается: незрячему нечем было бы оборвать длинный текст). Звук обрывают и
    // TalkBack (каждый свайп сбрасывает очереди всех приложений — приходит onStop, а не
    // onDone/onError), и следующее «Прослушать» — кнопку возвращаем сами во всех случаях.
    private var busyButton: View? = null
    private var busyRestore: (() -> Unit)? = null

    fun preview(button: View, text: String, params: Bundle? = null) {
        val ctx = applicationContext
        if (busyButton === button) { tts?.stop(); release(button); return }
        busyButton?.let { release(it) }
        busyButton = button
        busyRestore = showStop(button)
        tts?.shutdown()
        // голос — явно по имени выбранного: по языку система дала бы голос по умолчанию для языка, а образец — выбранным
        // имя — без SileroModels.data: разбор silero_ru.json на главном потоке не нужен
        val packs = Packs.installed(filesDir)
        val voice = Speaker.ttsName(Speaker.currentName(prefs.voice, SileroModels.speakers(ctx), packs) ?: Speaker.DEFAULT, packs)
        tts = TextToSpeech(ctx, { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.let { t -> t.voices?.firstOrNull { it.name == voice }?.let { t.setVoice(it) } }
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) { button.post { release(button) } }
                    override fun onError(utteranceId: String?) { button.post { release(button) } }
                    override fun onStop(utteranceId: String?, interrupted: Boolean) { button.post { release(button) } }
                })
                // длиннее система не берет вовсе
                if (tts?.speak(text.take(TextToSpeech.getMaxSpeechInputLength()), TextToSpeech.QUEUE_FLUSH, params, "preview") == TextToSpeech.ERROR) button.post { release(button) }
            } else button.post {
                showSnackbar(getString(R.string.preview_failed, status.toString()))
                release(button)
            }
        }, ctx.packageName).apply { setAudioAttributes(SoundTrial.SAMPLE) }
    }

    /** Кнопка на время звука — «Стоп»: у кнопки с текстом текст и значок, у значка — картинка и
     * описание для TalkBack. Возвращает, как вернуть прежний вид. */
    private fun showStop(button: View): () -> Unit {
        val stop = getString(R.string.stop)
        return when (button) {
            is com.google.android.material.button.MaterialButton -> {
                val text = button.text; val icon = button.icon
                button.text = stop; if (icon != null) button.setIconResource(R.drawable.ic_stop)
                val r = { button.text = text; button.icon = icon }; r
            }
            is android.widget.ImageView -> {
                val img = button.drawable; val desc = button.contentDescription
                button.setImageResource(R.drawable.ic_stop); button.contentDescription = stop
                // строку списка могли переиспользовать под другое слово — её описание не трогаем
                val r = { button.setImageDrawable(img); if (button.contentDescription == stop) button.contentDescription = desc }; r
            }
            else -> { {} }
        }
    }

    private var analyzing = false
    // «Разбор» с «Голоса» и из окна «Проверить» на вкладках списков: по сегментам — текст после
    // замен и то, что уходит в модель после нормализации и всех ударений (→, ударения над
    // буквой), тем же путём, что в SileroTtsService.synthSegment. Словари и модели читаются с диска — считаем в
    // фоновом потоке, диалог показываем на UI-потоке.
    fun analyze(text: String) {
        if (analyzing) return   // второе касание, пока считает, дало бы второе окно
        analyzing = true
        val ctx = applicationContext
        Thread {
            val report = try {
                val d = SileroModels.data(ctx)
                val packs = Packs.installed(ctx.filesDir)
                // фильтр символов — того движка, что озвучит: у cis-пака нет «!» и апострофа
                val speaker = Speaker.resolve(prefs.voice, d, packs) ?: Speaker.default(d, packs)
                val allowed = speaker?.sym?.allowed ?: d.sym.allowed
                val layer = Layers.of(speaker?.lang)
                val rules = prefs.rules()
                // те же акцентор и BERT, что у сервиса (SileroModels.shared); если сервис их выгрузил, Stress догрузит
                val models = SileroModels.shared(ctx)
                val lang = speaker?.lang ?: "ru"
                val stress = Stress(d, models, prefs.userDict(lang), rules, layer = layer)
                // «Разбор» — как «Прослушать»: запрос из самого приложения сервис читает по правилам книг
                // читает другой движок - показываем, что получит он (SynthJob.foreignText)
                val other = EnglishProxy.reader(ctx, prefs)
                val hints = prefs.systemReplacements(lang); val otherLook = ForeignText.look(prefs, lang, d); val otherRules = ForeignText.rules(prefs, rules)
                val otherStress = Stress(d, models, prefs.userDict(lang), otherRules, layer = layer)
                val enEngine = if (rules.on("en_proxy_books")) EnglishProxy.chosen(ctx, prefs.enEngine) else null
                val segments = speaker?.pack.withMorph { Pipeline.plan(text, d, prefs.sentencePauseMs, prefs.paragraphPauseMs, if (other == null) prefs.replacements(lang) else prefs.ownReplacements(lang), rules,
                    if (enEngine == null) 0 else prefs.enMinWords.coerceIn(English.MIN_WORDS, English.MAX_WORDS), layer = layer, allowed = allowed) }
                buildString {
                    // Пометки словами, не значками: «[¶]» и «→» TalkBack не произносит, «[речь]» — через скобки
                    for (seg in segments) {
                        appendLine(seg.text)
                        val marks = listOfNotNull(getString(R.string.analyze_speech).takeIf { seg.speech },
                            getString(R.string.analyze_paragraph).takeIf { seg.paragraph },
                            enEngine?.let { e -> getString(R.string.analyze_english, e.label).takeIf { seg.en } })
                        if (marks.isNotEmpty()) appendLine(marks.joinToString(", ").replaceFirstChar { it.uppercase() } + ".")
                        if (seg.en && enEngine != null) {
                            if (seg.breakMs > 0) appendLine(getString(R.string.analyze_pause, seg.breakMs))
                            appendLine(); continue
                        }
                        // монитор models — тот же, что у синтеза и выгрузки в сервисе: форварды не параллелим; акцентор —
                        // голоса разбора (сервис мог оставить акцентор другого языка)
                        if (other != null) {
                            val said = ForeignText.make(Marks.parse(seg.text, 0).text, otherLook) { t ->
                                val x = hints.apply(t).let { if (rules.on("yo_text")) YoDict.keepTextYo(it, t) else it }
                                synchronized(models) { models.ensureStress(speaker?.pack); speaker?.pack.withMorph { Pipeline.accent(x, d, otherStress, allowed, otherRules) } }
                            }
                            appendLine(getString(R.string.analyze_other, said))
                            if (seg.breakMs > 0) appendLine(getString(R.string.analyze_pause, seg.breakMs))
                            appendLine(); continue
                        }
                        val trace = ArrayList<String>().also { if (rules.on("verbose_log")) stress.trace = it }
                        val accented = synchronized(models) { models.ensureStress(speaker?.pack); speaker?.pack.withMorph { Pipeline.accent(seg.text, d, stress, allowed, rules) } }
                        appendLine(getString(R.string.analyze_model, stress.forModel(speaker?.base.orEmpty().let { b -> stress.ending(stress.onset(stress.stretchShort(if (speaker?.types == true) stress.dashGlue(accented) else accented), b), b) }).split(' ').joinToString(" ") { DictLines.accentDisplay(it) }))
                        // правило verbose_log — по проходам: какой поставил ударение, и вероятности акцентора по гласным слова
                        trace.forEach { appendLine(it) }
                        if (seg.breakMs > 0) appendLine(getString(R.string.analyze_pause, seg.breakMs))
                        appendLine()
                    }
                }.trimEnd()
            } catch (e: Exception) {
                e.toString()
            }
            runOnUiThread {
                analyzing = false
                // экран могли закрыть, пока считали — окно без Activity уронит show()
                if (isFinishing || isDestroyed) return@runOnUiThread
                MaterialAlertDialogBuilder(this)
                    .setTitle(R.string.analyze_title)
                    .setMessage(report)
                    .setPositiveButton(R.string.close, null)
                    .show()
            }
        }.start()
    }

    /** Возвращает button прежний вид, только если она всё ещё «занятая» — поздний callback от уже
     * остановленного (shutdown в preview()) движка не должен трогать кнопку следующего запроса. */
    private fun release(button: View) {
        if (busyButton === button) { busyRestore?.invoke(); busyRestore = null; busyButton = null }
    }

    override fun onDestroy() {
        busyButton?.let { release(it) }
        tts?.shutdown()
        super.onDestroy()
    }

    private var packsDialog: AlertDialog? = null

    /** Диалог со списком установленных паков; пересобирается после установки и удаления. */
    private fun showPacks() {
        packsDialog?.dismiss()
        val v = layoutInflater.inflate(R.layout.dialog_packs, null)
        val list = v.findViewById<LinearLayout>(R.id.packsList)
        val packs = Packs.installed(filesDir)
        // подсказка всегда видна, ссылка на Releases кликабельная как в «О программе»
        v.findViewById<TextView>(R.id.packsHint).let { Linkify.addLinks(it, Linkify.WEB_URLS); it.movementMethod = LinkMovementMethod.getInstance() }
        val noRussian = Speaker.lacksRussian(SileroModels.speakers(this), packs)
        v.findViewById<TextView>(R.id.packsNone).run {
            if (noRussian) setText(R.string.packs_no_russian)
            visibility = if (noRussian || Speaker.names(SileroModels.data(context), packs).isEmpty()) View.VISIBLE else View.GONE
        }
        for (p in packs) {
            val row = layoutInflater.inflate(R.layout.item_pack, list, false)
            row.findViewById<TextView>(R.id.title).text = p.title
            val info = resources.getQuantityString(R.plurals.pack_info, p.speakers.size, p.speakers.size, (p.size / 1048576).toInt(), p.license)
            // язык пака виден, только если он не русский: остальных паков это не касается
            row.findViewById<TextView>(R.id.info).text = if (p.lang == "ru") info
                else "$info, " + getString(R.string.pack_lang, Layers.of(p.lang).locale.getDisplayLanguage(ConfigurationCompat.getLocales(resources.configuration)[0] ?: Locale.getDefault()))
            // TalkBack: у каждого пака своя «Удалить» — без имени их не различить
            row.findViewById<Button>(R.id.delete).contentDescription = getString(R.string.pack_delete_named, p.title)
            row.findViewById<Button>(R.id.delete).setOnClickListener {
                val last = Speaker.lastVoice(p.id, packs)
                MaterialAlertDialogBuilder(this).setTitle(R.string.pack_delete_title)
                    .setMessage((if (last) getString(R.string.pack_delete_last) + "\n\n" else "") + getString(R.string.pack_delete_confirm, p.title))
                    .setPositiveButton(R.string.pack_delete) { _, _ ->
                        Packs.delete(filesDir, p.id)
                        releaseModels(p.id)
                        // голос удалённого пака — на штатный; save фрагмента после этого его не вернёт (окно пересоздаётся).
                        // Пак ru в full (после lite) — те же голоса встроены: «ru/aidar» → «aidar», не на xenia.
                        val same = Speaker.builtin && p.id == Speaker.RU_PACK
                        if (prefs.voice.startsWith(p.id + "/")) prefs.voice = if (same) prefs.voice.substringAfter('/') else Speaker.DEFAULT
                        if (prefs.quoteVoice.startsWith(p.id + "/")) prefs.quoteVoice = if (same) prefs.quoteVoice.substringAfter('/') else ""
                        refreshPages(getString(R.string.pack_deleted))
                    }
                    .setNegativeButton(if (last) R.string.pack_keep else R.string.cancel, null).show()
            }
            list.addView(row)
        }
        v.findViewById<Button>(R.id.packsInstall).setOnClickListener { it.picks { packLauncher.launch(arrayOf("application/zip", "*/*")) } }
        packsDialog = MaterialAlertDialogBuilder(this).setTitle(R.string.packs_title).setView(v)
            .setPositiveButton(R.string.close, null).show()
    }

    /** Копирование ~90 МБ идёт в фоне под неотменяемым индикатором. */
    private fun installPack(uri: Uri) {
        val progress = MaterialAlertDialogBuilder(this).setTitle(R.string.packs_installing).setMessage(R.string.packs_installing_hint).setCancelable(false).show()
        Thread {
            val result = runCatching {
                contentResolver.openInputStream(uri)?.use { Packs.install(it, filesDir) } ?: throw IllegalStateException(getString(R.string.err_open_file))
            }
            result.onSuccess { releaseModels(it.id) }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                progress.dismiss()
                result.onSuccess { refreshPages(getString(R.string.pack_installed, it.title)) }
                    .onFailure { showSnackbar(errorText(it)) }
            }
        }.start()
    }

    /** Пак [id] поставлен заново или удалён: его модули прежней версии (тройка, акцентор) не должны жить дальше, чужие
     * не трогаем (releasePack). release() под монитором дождётся текущего forward сервиса — поэтому не на главном потоке;
     * следующий запрос загрузит заново. */
    private fun releaseModels(id: String) {
        val ctx = applicationContext
        Thread { SileroModels.shared(ctx).releasePack(id) }.start()
    }

    /** Списки голосов в фрагментах — lazy от установленных паков: пересоздаём окно, как после импорта
     * настроек; новое окно показывает Snackbar и снова открывает диалог паков. */
    private fun refreshPages(message: String) {
        // Фрагменты не сохраняются в onPause после finish(): их save() вернул бы голос удалённого пака.
        intent.putExtra(EXTRA_IMPORT_DONE, true)
        packsDialog?.dismiss()
        finish()
        startActivity(Intent(this, SettingsActivity::class.java).putExtra(EXTRA_SNACK, message).putExtra(EXTRA_SHOW_PACKS, true))
        overridePendingTransition(0, 0)
    }

    companion object {
        // internal: PageFragment.onPause читает его, чтобы не затирать только что
        // импортированные файлы устаревшими полями старых фрагментов при recreate().
        internal const val EXTRA_IMPORT_DONE = "import_done"
        /** Настройки сейчас меняет файл; одно на процесс, главный поток. */
        private var change: Change? = null
        internal const val EXTRA_SNACK = "snack"
        internal const val EXTRA_SHOW_PACKS = "show_packs"
        internal const val EXTRA_TAB = "tab"
        /** Номер вкладки «Профили» в pages — для плитки в шторке. */
        internal const val TAB_PROFILES = 5
        internal const val TAB_VOICE = 0
        private const val TAB_AUDIT = 4
        private const val TAB_STRESS = 2; private const val TAB_REPLACE = 3
        private const val EXTRA_NAMES = "names"
        private const val EXTRA_LINE = "line"
        private const val EXTRA_ADD = "add"
        /** Строка [line] своего списка [list] в редакторе; "назад" - обратно. */
        fun line(ctx: Context, kind: Dicts.Kind, list: String, line: String): Intent {
            Prefs(ctx).setCurrent(kind, list)
            return Intent(ctx, SettingsActivity::class.java).putExtra(EXTRA_TAB, if (kind == Dicts.Kind.STRESS) TAB_STRESS else TAB_REPLACE).putExtra(EXTRA_LINE, line)
        }
        /** Окно замены со строкой [line], которой в списке [list] может еще не быть; записывает его "Сохранить". */
        fun add(ctx: Context, list: String, line: String): Intent = line(ctx, Dicts.Kind.REPLACE, list, line).putExtra(EXTRA_ADD, true)
        fun dicts(ctx: Context): Intent = Intent(ctx, SettingsActivity::class.java).putExtra(EXTRA_TAB, TAB_STRESS)
        /** Вкладка "Проверка": на ней идет разметка книг ([AccentService]). */
        fun audit(ctx: Context): Intent = Intent(ctx, SettingsActivity::class.java).putExtra(EXTRA_TAB, TAB_AUDIT)
        /** Имена открытой в плеере книги; "назад" - обратно в нее. */
        fun names(ctx: Context): Intent = Intent(ctx, SettingsActivity::class.java).putExtra(EXTRA_TAB, TAB_AUDIT).putExtra(EXTRA_NAMES, true)
    }
}

/** Системный экран «Звук» (эффекты вроде Dolby Atmos живут там); без него — Snackbar на [anchor]. */
fun Context.openSysSoundSettings(anchor: View) {
    try {
        startActivity(Intent(android.provider.Settings.ACTION_SOUND_SETTINGS))
    } catch (e: ActivityNotFoundException) {
        snack(anchor, getString(R.string.sound_settings_missing))
    }
}

/** Список приложений с экономией заряда: чужая читалка есть только в нём. На прошивке без него — страница RuVoice. */
fun Context.openSysBatterySettings() {
    try {
        startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
    } catch (e: ActivityNotFoundException) {
        startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }
}

/** Системный экран «Синтез речи»; на прошивке без него — Snackbar на [anchor]. */
fun Context.openSysTtsSettings(anchor: View) {
    try {
        startActivity(Intent("com.android.settings.TTS_SETTINGS"))
    } catch (e: ActivityNotFoundException) {
        snack(anchor, getString(R.string.sys_settings_missing))
    }
}
