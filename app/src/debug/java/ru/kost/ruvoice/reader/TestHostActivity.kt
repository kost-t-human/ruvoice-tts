package ru.kost.ruvoice.reader

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.view.WindowManager

/** Пустая активити для инструментальных тестов PageView (только debug). Видна поверх экрана блокировки:
 *  телефон гаснет посреди прогона, а без отрисовки тесты встают. */
class TestHostActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true) }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }
}
