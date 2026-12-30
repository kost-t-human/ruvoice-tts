package ru.kost.ruvoice

import android.content.Context
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar

/** «О программе» из меню ⋮: группа в Telegram, кнопка поддержки, версия, исходники и лицензии. */
class AboutActivity : AppCompatActivity() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(UiLook.attach(this, base, UiLook.By.ENGINE))

    override fun onCreate(savedInstanceState: Bundle?) {
        UiLook.paint(this)
        super.onCreate(savedInstanceState)
        UiLook.edges(this)
        setContentView(R.layout.activity_about)
        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        findViewById<MaterialToolbar>(R.id.toolbar).run { setNavigationOnClickListener { finish() }; wholeTitle() }
        findViewById<TextView>(R.id.body).text = getString(R.string.about_body, packageManager.getPackageInfo(packageName, 0).versionName) +
            Packs.installed(filesDir).joinToString("") { getString(R.string.about_pack, it.title, it.source, it.license) }
        fun open(url: String) {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: ActivityNotFoundException) {
                snack(root, getString(R.string.browser_missing))
            }
        }
        findViewById<View>(R.id.support).setOnClickListener { open(SUPPORT_URL) }
        findViewById<View>(R.id.releases).setOnClickListener { open(RELEASES_URL) }
    }

    companion object {
        const val SUPPORT_URL = "https://pay.cloudtips.ru/p/ddc25c30"
        const val RELEASES_URL = "https://ruvoice-tts.github.io"
    }
}
