package io.legado.app.help.storage

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.legado.app.constant.BookType
import io.legado.app.data.entities.BookProgress
import java.io.InputStream
import java.util.zip.ZipInputStream

/** Read only the shelf entry. Never unpack preferences, layouts or book files in this mode. */
internal object ProgressRestore {
    fun read(input: InputStream): List<BookProgress> {
        ZipInputStream(input).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: return emptyList()
                if (entry.name != "bookshelf.json" || entry.isDirectory) continue
                val reader = JsonReader(zip.bufferedReader())
                val positions = mutableListOf<BookProgress>()
                reader.beginArray()
                while (reader.hasNext()) {
                    val item = JsonParser.parseReader(reader)
                    if (item.isJsonObject) item.asJsonObject.progress()?.let(positions::add)
                }
                reader.endArray()
                require(reader.peek() == JsonToken.END_DOCUMENT) { "书架数据格式错误" }
                return positions
            }
        }
    }

    // Missing coordinates must not silently default to the first page.
    private fun JsonObject.progress(): BookProgress? {
        fun field(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString
        val type = field("type")?.toIntOrNull() ?: 0
        if (type and BookType.notShelf != 0) return null
        val name = field("name")?.takeIf { it.isNotBlank() } ?: return null
        val author = field("author") ?: return null
        val index = field("durChapterIndex")?.toIntOrNull() ?: return null
        val pos = field("durChapterPos")?.toIntOrNull() ?: return null
        val time = field("durChapterTime")?.toLongOrNull() ?: return null
        if (index !in 0 until Int.MAX_VALUE || pos !in 0 until Int.MAX_VALUE || time <= 0) return null
        return BookProgress(name, author, index, pos, time, field("durChapterTitle"))
    }
}
