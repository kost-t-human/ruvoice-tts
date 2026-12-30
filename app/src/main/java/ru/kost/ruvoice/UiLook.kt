package ru.kost.ruvoice

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Typeface
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.DynamicColors
import com.google.android.material.textfield.TextInputLayout
import com.google.android.material.theme.MaterialComponentsViewInflater
import ru.kost.ruvoice.reader.Fonts
import ru.kost.ruvoice.reader.ReaderTheme
import ru.kost.ruvoice.reader.ReadingPrefs
import ru.kost.ruvoice.reader.SystemType
import ru.kost.ruvoice.reader.darkBg
import ru.kost.ruvoice.reader.systemNight
import java.io.File
import java.util.WeakHashMap

/** Вид настроек, библиотеки и меню: окно "Язык и тема" ([showUiDialog]). Страницы книги он не касается, у нее свои настройки (ReadingPrefs).
 * Лежит рядом с днем и ночью ([App.nightMode]): не в профилях и не в экспорте. */
object UiLook {
    /** Чей экран: у книги меню и окна не должны слепить поверх темной страницы, библиотека и настройки плеера темнеют вместе с ней. */
    enum class By { ENGINE, BOOKS, READER }

    /** Темы сверх "как в системе", светлой и темной; цвета - values/ui_look.xml. */
    val THEMES = listOf(ReaderTheme.PAPER, ReaderTheme.SEPIA, ReaderTheme.GRAY, ReaderTheme.BLACK, ReaderTheme.CONTRAST, ReaderTheme.WHITE_ON_BLACK, ReaderTheme.YELLOW_ON_BLACK)
    private val STYLES = mapOf(ReaderTheme.PAPER to R.style.Ui_PAPER, ReaderTheme.SEPIA to R.style.Ui_SEPIA, ReaderTheme.GRAY to R.style.Ui_GRAY, ReaderTheme.BLACK to R.style.Ui_BLACK, ReaderTheme.WHITE to R.style.Ui_WHITE,
        ReaderTheme.CONTRAST to R.style.Ui_CONTRAST, ReaderTheme.WHITE_ON_BLACK to R.style.Ui_WHITE_ON_BLACK, ReaderTheme.YELLOW_ON_BLACK to R.style.Ui_YELLOW_ON_BLACK)
    val ACCENTS = listOf(R.string.ui_accent_system, R.string.reader_hl_amber, R.string.reader_hl_green, R.string.reader_hl_blue, R.string.reader_hl_red)
    private val ACCENT_STYLES = listOf(0, R.style.Ui_accent_amber, R.style.Ui_accent_green, R.style.Ui_accent_blue, R.style.Ui_accent_red)
    const val SIZE_MIN = 85; const val SIZE_MAX = 150; const val SIZE_STEP = 5

    /** [theme] null - день и ночь из [App.nightMode]; [font] "" - системный, "serif" или путь к своему ([Fonts]); [size] - процент к размеру системы. */
    data class Set(val theme: ReaderTheme? = null, val likeBook: Boolean = false, val accent: Int = 0, val font: String = "", val size: Int = 100)

    private fun sp(ctx: Context): SharedPreferences = ctx.applicationContext.getSharedPreferences("ui", Context.MODE_PRIVATE)
    fun get(ctx: Context): Set = sp(ctx).run {
        Set(THEMES.firstOrNull { it.name == getString("theme", null) }, getBoolean("likeBook", false), getInt("accent", 0).takeIf(ACCENTS.indices::contains) ?: 0, getString("font", "")!!, getInt("size", 100).coerceIn(SIZE_MIN, SIZE_MAX))
    }
    fun put(ctx: Context, s: Set) = sp(ctx).edit().putString("theme", s.theme?.name).putBoolean("likeBook", s.likeBook).putInt("accent", s.accent).putString("font", s.font).putInt("size", s.size).apply()

    /** Готовая тема для цветов страницы: у своей и у картинки - ближайшая по фону из таких же темных или светлых. */
    internal fun near(page: ReaderTheme, bg: Int): ReaderTheme {
        STYLES.keys.firstOrNull { it == page && it.bg == bg }?.let { return it }
        fun far(t: ReaderTheme) = listOf(16, 8, 0).sumOf { s -> ((t.bg shr s and 255) - (bg shr s and 255)).let { it * it } }
        return listOf(ReaderTheme.WHITE, ReaderTheme.PAPER, ReaderTheme.SEPIA, ReaderTheme.GRAY, ReaderTheme.BLACK).filter { it.dark == darkBg(bg) }.minBy(::far)
    }

    /** Что получится у экрана: день или ночь ([mode] для AppCompat) и цвета, null - обычные. */
    internal data class Look(val mode: Int, val colors: ReaderTheme?, val set: Set)
    internal fun look(ctx: Context, by: By): Look {
        val s = get(ctx); val book = ReadingPrefs(ctx); val night = ctx.systemNight(); val follows = book.theme == ReaderTheme.SYSTEM
        val chosen = if (s.likeBook) near(book.theme.resolve(night), book.colors(night).bg) else s.theme
        val colors = chosen?.takeIf { by != By.READER || it.dark == book.night(night) }
        fun mode(dark: Boolean) = if (dark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        return Look(when {
            colors != null -> mode(colors.dark)
            by == By.READER && !follows -> mode(book.dark)
            by == By.BOOKS && book.dark -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_UNSPECIFIED
        }, colors, s)
    }

    /** С каким видом построен экран. */
    private val built = WeakHashMap<AppCompatActivity, Pair<By, Look>>()

    /** Из attachBaseContext: день или ночь и размер букв. */
    fun attach(a: AppCompatActivity, base: Context, by: By): Context {
        val l = look(base, by); built[a] = by to l
        a.delegate.localNightMode = l.mode
        val scale = scale(base.resources.configuration.fontScale, l.set.size)
        return if (l.set.size == 100) base else base.createConfigurationContext(Configuration().apply { fontScale = scale })
    }
    /** Крупнее двух раз экраны не рассчитаны, если этого не попросила сама система. */
    internal fun scale(system: Float, size: Int) = (system * size / 100).let { if (size > 100) minOf(it, maxOf(system, 2f)) else it }

    /** Первым делом в onCreate: цвета. */
    fun paint(a: AppCompatActivity) {
        DynamicColors.applyToActivityIfAvailable(a)
        val l = built[a]?.second ?: return
        l.colors?.let { a.theme.applyStyle(STYLES.getValue(it), true) }
        if (l.set.accent > 0) a.theme.applyStyle(ACCENT_STYLES[l.set.accent], true)
    }

    /** Под панелями системы - фон окна. Полоса с кнопками телефона своего цвета не меняет, у темы с фоном не белым и не черным она выглядела бы чужой. */
    fun edges(a: AppCompatActivity) {
        val bg = built[a]?.second?.colors ?: return a.enableEdgeToEdge()
        // до Android 8 кнопки телефона всегда белые: на светлом под ними темная пелена
        a.enableEdgeToEdge(navigationBarStyle = if (bg.dark) SystemBarStyle.dark(bg.bg) else SystemBarStyle.light(bg.bg, if (Build.VERSION.SDK_INT >= 26) bg.bg else 0x801B1B1B.toInt()))
    }

    /** Вид сменили: экран строится заново, и ответ true. */
    fun refresh(a: AppCompatActivity): Boolean {
        val (by, was) = built[a] ?: return false
        val now = look(a, by); if (now == was) return false
        built[a] = by to now
        val dark = a.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val turns = dark != when (now.mode) { AppCompatDelegate.MODE_NIGHT_YES -> true; AppCompatDelegate.MODE_NIGHT_NO -> false; else -> a.systemNight() }
        a.delegate.localNightMode = now.mode
        val same = !turns && now.colors == was.colors && now.set == was.set   // темная книга на темном телефоне: на экране ничего не поменялось
        if (!turns && !same) a.recreate()   // а смену дня и ночи доводит сам AppCompat
        return !same
    }
    /** Для экрана книги: он сравнивает все свои настройки сам. */
    fun key(a: AppCompatActivity): Any = look(a, By.READER)

    // --- шрифт ---

    private var faces: Pair<String, List<Typeface>?>? = null
    /** Обычный, жирный, курсив, жирный курсив; null - шрифт системы, в том числе когда своего файла уже нет. */
    private fun faces(ctx: Context): List<Typeface>? {
        val font = sp(ctx).getString("font", "")!!
        faces?.let { if (it.first == font) return it.second }
        val face = when {
            font.isEmpty() -> null
            font == "serif" -> SystemType.serif(ctx.applicationContext)
            Fonts.own(Fonts.dir(ctx), font) && File(font).exists() -> try { Typeface.createFromFile(font) } catch (e: Exception) { null }
            else -> null
        }
        return face?.let { f -> List(4) { Typeface.create(f, it) } }.also { faces = font to it }
    }

    private fun dress(v: View, faces: List<Typeface>) {
        if (v is TextInputLayout) { if (v.typeface !in faces) v.typeface = faces[0] }
        if (v is TextView) {
            val t = v.typeface; if (t != null && (t in faces || t == Typeface.MONOSPACE)) return
            val bold = t != null && (t.isBold || Build.VERSION.SDK_INT >= 28 && t.weight >= 600)
            v.typeface = faces[(if (bold) 1 else 0) + if (t?.isItalic == true) 2 else 0]
        }
    }
    private fun all(v: View, faces: List<Typeface>) { dress(v, faces); if (v is ViewGroup) for (i in 0 until v.childCount) all(v.getChildAt(i), faces) }

    /** Надпись из разметки: шрифт сразу, а за ней - всему ее окну. Заголовки шапок и строки, собранные кодом, через разметку не проходят,
     * а жирный в списках ставят поверх шрифта системы. */
    internal fun dressed(v: View) {
        val f = faces(v.context) ?: return
        dress(v, f)
        v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewDetachedFromWindow(v: View) {}
            override fun onViewAttachedToWindow(v: View) {
                v.removeOnAttachStateChangeListener(this)
                val root = v.rootView; if (root.getTag(R.id.ui_font) != null) return
                root.setTag(R.id.ui_font, f); root.viewTreeObserver.addOnGlobalLayoutListener { all(root, f) }
            }
        })
    }
}

/** Создает надписи и кнопки из разметки (viewInflaterClass в Theme.RuVoice, AppCompat зовет его по имени). */
class UiInflater : MaterialComponentsViewInflater() {
    override fun createTextView(c: Context, a: AttributeSet?) = super.createTextView(c, a).also(UiLook::dressed)
    override fun createButton(c: Context, a: AttributeSet) = super.createButton(c, a).also(UiLook::dressed).also(::tips)
    /** Кнопки Material в разметке названы полным именем, их AppCompat отдает сюда. */
    override fun createView(c: Context, name: String, a: AttributeSet): View? = if (name == MaterialButton::class.java.name) MaterialButton(c, a).also(UiLook::dressed).also(::tips) else super.createView(c, name, a)
    override fun createImageButton(c: Context?, a: AttributeSet?) = super.createImageButton(c, a).also(::tips)
    /** Подсказка по долгому нажатию каждой кнопке без слов. Название берется в миг касания: у многих кнопок оно меняется. До Android 8
     * подсказка заняла бы долгое нажатие кнопки, там она только у кнопок с [tip]. */
    @SuppressLint("ClickableViewAccessibility")   // касание идет дальше, кнопке
    private fun tips(v: View) { if (Build.VERSION.SDK_INT >= 26) v.setOnTouchListener { b, e ->
        if (e.actionMasked == MotionEvent.ACTION_DOWN && (b.tooltipText == null || b.getTag(R.id.auto_tip) != null) && (b as? TextView)?.text.isNullOrEmpty()) { b.tooltipText = b.contentDescription; b.setTag(R.id.auto_tip, true) }
        false
    } }
    override fun createCheckBox(c: Context?, a: AttributeSet?) = super.createCheckBox(c, a).also(UiLook::dressed)
    override fun createRadioButton(c: Context?, a: AttributeSet?) = super.createRadioButton(c, a).also(UiLook::dressed)
    override fun createCheckedTextView(c: Context?, a: AttributeSet?) = super.createCheckedTextView(c, a).also(UiLook::dressed)
    override fun createEditText(c: Context?, a: AttributeSet?) = super.createEditText(c, a).also(UiLook::dressed)
}
