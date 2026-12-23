package ru.kost.ruvoice

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Process
import androidx.appcompat.app.AppCompatDelegate

/** Тема из диалога «Язык и тема»: AppCompat режим ночи не запоминает, ставим при старте процесса.
 * Отдельный файл prefs: не в профилях, не в экспорте и не в отпечатке кэша фраз (Prefs.stamp). */
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 28 && Process.isIsolated()) return   // разбор PDF (book/PdfService): настройки ему недоступны, чтение роняет процесс
        AppCompatDelegate.setDefaultNightMode(nightMode(this))
    }

    companion object {
        private fun ui(ctx: Context) = ctx.getSharedPreferences("ui", Context.MODE_PRIVATE)
        fun nightMode(ctx: Context) = ui(ctx).getInt("night", AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM)
        fun setNightMode(ctx: Context, mode: Int) {
            ui(ctx).edit().putInt("night", mode).apply()
            AppCompatDelegate.setDefaultNightMode(mode)
        }
        /** Про этот телефон: в облако и на новый не уходит (backup_rules.xml, data_extraction_rules.xml). */
        private fun device(ctx: Context) = ctx.getSharedPreferences("device", Context.MODE_PRIVATE)
        /** Уведомления уже просили: второй раз не спрашивать, что бы ни ответили. */
        fun notifyAsked(ctx: Context) = device(ctx).getBoolean("notify_asked", false)
        fun setNotifyAsked(ctx: Context) = device(ctx).edit().putBoolean("notify_asked", true).apply()
        /** О батарее уже сказали. */
        fun batteryTold(ctx: Context) = device(ctx).getBoolean("battery_told", false)
        fun setBatteryTold(ctx: Context) = device(ctx).edit().putBoolean("battery_told", true).apply()
        /** Папка последней записи книги, с нее начинает системный выбор места. Права на нее нет. */
        fun recordPlace(ctx: Context): Uri? = device(ctx).getString("record_place", null)?.let(Uri::parse)
        fun setRecordPlace(ctx: Context, place: Uri?) = device(ctx).edit().putString("record_place", place?.toString()).apply()
    }
}
