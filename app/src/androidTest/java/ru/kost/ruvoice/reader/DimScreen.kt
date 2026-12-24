package ru.kost.ruvoice.reader

import org.junit.runner.Description
import org.junit.runner.notification.RunListener

/** Экран книги на тестах темный, какую бы яркость чтения ни ставили: am instrument -e listener ru.kost.ruvoice.reader.DimScreen. */
class DimScreen : RunListener() {
    override fun testRunStarted(description: Description) { glow = 0.05f }
}
