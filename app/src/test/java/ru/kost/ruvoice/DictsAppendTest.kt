package ru.kost.ruvoice

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DictsAppendTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun lineGoesOnItsOwnLine() {
        val f = Dicts.file(tmp.root, Dicts.Kind.STRESS, Dicts.MAIN)
        assertNull("файла не было", Dicts.appendLine(tmp.root, Dicts.Kind.STRESS, Dicts.MAIN, "замок зам+ок"))
        assertEquals("замок зам+ок\n", f.readText())
        f.writeText("")
        assertEquals("", Dicts.appendLine(tmp.root, Dicts.Kind.STRESS, Dicts.MAIN, "замок зам+ок"))
        assertEquals("замок зам+ок\n", f.readText())
        f.writeText("берег б+ерег")
        assertEquals("берег б+ерег", Dicts.appendLine(tmp.root, Dicts.Kind.STRESS, Dicts.MAIN, "замок зам+ок"))
        assertEquals("берег б+ерег\nзамок зам+ок\n", f.readText())
        // отмена: только своя строка, дописанное после нее цело; строку уже поправили - ничего не трогать
        f.appendText("мука мук+а\n")
        Dicts.removeLine(tmp.root, Dicts.Kind.STRESS, Dicts.MAIN, "замок зам+ок")
        assertEquals("берег б+ерег\nмука мук+а\n", f.readText())
        Dicts.removeLine(tmp.root, Dicts.Kind.STRESS, Dicts.MAIN, "замок зам+ок")
        assertEquals("берег б+ерег\nмука мук+а\n", f.readText())
    }
}
