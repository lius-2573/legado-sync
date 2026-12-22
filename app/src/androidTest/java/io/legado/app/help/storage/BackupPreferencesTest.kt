package io.legado.app.help.storage

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupPreferencesTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun roundTripTypedXmlAndReplaceRatherThanReuseCachedKeys() {
        val xml = tmp.newFile("config.xml")
        val values = mapOf("a&b" to "<中文>\n\"text\" & more", "empty" to "", "long" to Long.MAX_VALUE,
            "bool" to true, "float" to 1.25f, "i" to -1)
        BackupPreferences.write(xml, values)
        assertEquals(values, BackupPreferences.read(xml))
        BackupPreferences.write(xml, mapOf("empty" to "changed"))
        assertEquals(mapOf("empty" to "changed"), BackupPreferences.read(xml))
    }

    @Test fun acceptsAndroidSharedPreferencesXmlAndIgnoresUnsupportedTypes() {
        val xml = tmp.newFile("legacy.xml")
        xml.writeText("""<?xml version='1.0' encoding='utf-8' standalone='yes' ?>
            <map><boolean name="old" value="false" />
            <string name="text">a &amp; b</string><string name="empty" />
            <set name="ignored"><string>entry</string></set><int name="i" value="42" /></map>""")
        assertEquals(mapOf("old" to false, "text" to "a & b", "empty" to "", "i" to 42), BackupPreferences.read(xml))
    }

    @Test fun corruptPreferencesAreNotPartiallyApplied() {
        val xml = tmp.newFile("bad.xml")
        xml.writeText("<map><string name=\"first\">ok</string><string name=\"broken\">")
        assertNull(BackupPreferences.read(xml))
    }
}
