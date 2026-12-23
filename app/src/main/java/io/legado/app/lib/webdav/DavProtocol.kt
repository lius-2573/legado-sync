package io.legado.app.lib.webdav

import okhttp3.HttpUrl
import java.lang.ref.WeakReference
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** HTTP dates already contain an offset. Never interpret their fields in the device's zone. */
internal object DavProtocol {
    fun modifiedMillis(value: String?): Long? {
        if (value.isNullOrBlank()) return null
        return try {
            OffsetDateTime.parse(value.trim(), DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            null
        }
    }

    // Never turn a malformed ETag (notably '*') into an unconditional replacement.
    private val strongTag = Regex("\"[!#-~\\x80-\\xff]*\"")

    fun strongETag(value: String?) = value?.takeIf { strongTag.matches(it) }

    // Nutstore expects its unquoted token verbatim in If-Match. This is not a
    // standard strong ETag and must not enable conditional GET / cache reuse.
    private val nutstoreTag = Regex("[A-Za-z0-9._~+/:=-]+")

    inline fun writeCondition(
        exists: Boolean, etag: String?, modified: String?, target: HttpUrl? = null,
        missing: () -> Pair<String, String> = { error("缺少有效 WebDAV 文件版本，暂停覆盖") }
    ): Pair<String, String> {
        if (!exists) return "If-None-Match" to "*"
        strongETag(etag)?.let { return "If-Match" to it }
        if (target != null && target.isHttps && target.host == "dav.jianguoyun.com" &&
            target.port == 443 && target.encodedPath.startsWith("/dav/") &&
            etag != null && !etag.startsWith("W/", ignoreCase = true) && nutstoreTag.matches(etag)
        ) return "If-Match" to etag
        if (modified != null && modifiedMillis(modified) != null) return "If-Unmodified-Since" to modified
        return missing()
    }
}

internal class DavHttpFailure(val code: Int) : IllegalStateException(when (code) {
    401 -> "WebDAV 认证失败，请检查账号和应用密码（401）"
    403 -> "WebDAV 无访问权限，请检查目录权限（403）"
    412 -> "云端进度已变化，请重新同步（412）"
    else -> "WebDAV 请求失败（HTTP $code）"
})

/** One in-memory credential session. A late GET cannot repopulate a cache invalidated by PUT. */
internal class DavVersionCache<T>(private val capacity: Int = 128) {
    data class Snapshot<T>(val value: T?, val epoch: Long)

    private val values = LinkedHashMap<String, T>(16, 0.75f, true)
    private var account = WeakReference<Any>(null)
    private var epoch = 0L

    @Synchronized
    fun snapshot(owner: Any, path: String): Snapshot<T> {
        if (owner !== account.get()) {
            account = WeakReference(owner)
            values.clear()
            epoch++
        }
        return Snapshot(values[path], epoch)
    }

    @Synchronized
    fun isCurrent(owner: Any, path: String, snapshot: Snapshot<T>): Boolean =
        owner === account.get() && snapshot.value != null && values[path] === snapshot.value

    @Synchronized
    fun store(path: String, snapshot: Snapshot<T>, value: T?) {
        if (snapshot.epoch != epoch) return
        if (value == null) values.remove(path) else values[path] = value
        if (values.size > capacity) values.remove(values.keys.first())
    }

    @Synchronized
    fun invalidate(owner: Any, path: String) {
        if (owner !== account.get()) return
        epoch++
        values.remove(path)
    }
}
