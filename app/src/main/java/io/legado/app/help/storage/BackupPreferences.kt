package io.legado.app.help.storage

import android.util.Xml
import io.legado.app.constant.AppLog
import org.xmlpull.v1.XmlPullParser
import java.io.File

/** Android SharedPreferences XML without reusing the process-wide cached "config" instance. */
internal object BackupPreferences {
    fun write(file: File, values: Map<String, *>) {
        file.outputStream().buffered().use { output ->
            val xml = Xml.newSerializer()
            xml.setOutput(output, "UTF-8")
            xml.startDocument("UTF-8", true)
            xml.startTag(null, "map")
            for ((key, value) in values) {
                val type = when (value) {
                    is String -> "string"
                    is Boolean -> "boolean"
                    is Int -> "int"
                    is Float -> "float"
                    is Long -> "long"
                    else -> continue
                }
                xml.startTag(null, type).attribute(null, "name", key)
                if (value is String) xml.text(value)
                else xml.attribute(null, "value", value.toString())
                xml.endTag(null, type)
            }
            xml.endTag(null, "map")
            xml.endDocument()
        }
    }

    fun read(file: File): Map<String, Any>? {
        if (!file.isFile) return null
        return try {
            file.inputStream().buffered().use { input ->
                val xml = Xml.newPullParser()
                xml.setInput(input, "UTF-8")
                check(xml.nextTag() == XmlPullParser.START_TAG && xml.name == "map")
                val values = mutableMapOf<String, Any>()
                while (xml.next() != XmlPullParser.END_DOCUMENT) {
                    if (xml.eventType != XmlPullParser.START_TAG || xml.depth != 2) continue
                    val key = xml.getAttributeValue(null, "name") ?: continue
                    val value = xml.getAttributeValue(null, "value")
                    values[key] = when (xml.name) {
                        "string" -> xml.nextText()
                        "boolean" -> value?.toBooleanStrictOrNull() ?: continue
                        "int" -> value?.toIntOrNull() ?: continue
                        "long" -> value?.toLongOrNull() ?: continue
                        "float" -> value?.toFloatOrNull() ?: continue
                        else -> continue
                    }
                }
                values
            }
        } catch (_: Exception) {
            AppLog.put("读取备份偏好设置失败，已保留本机设置")
            null
        }
    }
}
