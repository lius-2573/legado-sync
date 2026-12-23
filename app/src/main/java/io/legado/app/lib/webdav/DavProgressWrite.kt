package io.legado.app.lib.webdav

import io.legado.app.help.http.newCallResponse
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.parser.Parser

internal fun Response.progressText(): String {
    val body = requireNotNull(body)
    check(!body.source().request(64 * 1024L + 1)) { "云端进度文件过大" }
    return body.string()
}

internal suspend fun OkHttpClient.putProgress(
    target: HttpUrl, json: String, old: WebDav.Version?, checkCurrent: () -> Unit
) {
    val (key, value) = DavProtocol.writeCondition(old != null, old?.etag, old?.modified, target) {
        // Some servers expose validators only via PROPFIND. Don't probe on read-only polls.
        val condition = progressProperties(target)
        // Never pair a newer validator with the old body used to decide PUSH. Even if
        // the server ignores conditional GET, a changed or deleted file stops this write.
        newCallResponse {
            url(target)
            header("Cache-Control", "no-cache")
            header("Accept-Encoding", "identity")
            header(condition.first, condition.second)
        }.use {
            if (it.code != 200) throw DavHttpFailure(it.code)
            check(it.progressText() == checkNotNull(old).json) { "云端进度已变化，请重新同步" }
        }
        checkCurrent()
        condition
    }
    newCallResponse {
        url(target)
        header(key, value)
        put(json.toRequestBody("application/json".toMediaType()))
    }.use { if (it.code !in listOf(200, 201, 204)) throw DavHttpFailure(it.code) }
}

private const val VERSION_PROPS = """<propfind xmlns="DAV:">
    <prop><getetag/><getlastmodified/></prop></propfind>"""

private suspend fun OkHttpClient.progressProperties(target: HttpUrl): Pair<String, String> {
    val xml = newCallResponse {
        url(target)
        header("Depth", "0")
        header("Cache-Control", "no-cache")
        method("PROPFIND", VERSION_PROPS.toRequestBody("application/xml".toMediaType()))
    }.use {
        if (it.code != 207 && it.code != 200) throw DavHttpFailure(it.code)
        it.progressText()
    }
    val response = Jsoup.parse(xml, Parser.xmlParser()).davChildren("multistatus").singleOrNull()
        ?.davChildren("response")?.singleOrNull()
    val href = response?.davChildren("href")?.singleOrNull()?.text()?.takeIf { it.isNotBlank() }
    val resource = href?.let { target.resolve(it) }
    check(response != null && resource != null && resource.scheme == target.scheme &&
        resource.host == target.host && resource.port == target.port &&
        resource.pathSegments == target.pathSegments && resource.query == target.query
    ) { "无法核对 WebDAV 进度文件路径，暂停覆盖" }
    val props = response.davChildren("propstat").filter {
        it.davChildren("status").singleOrNull()?.text()?.split(' ')?.getOrNull(1) == "200"
    }.mapNotNull { it.davChildren("prop").singleOrNull() }
    fun property(name: String) = props.flatMap { it.davChildren(name) }.singleOrNull()?.text()
    return DavProtocol.writeCondition(true, property("getetag"), property("getlastmodified"), target)
}

// Match DAV properties in their own scope, including default and locally declared prefixes.
private fun Element.davChildren(name: String) = children().filter { child ->
    val tag = child.tagName()
    if (tag.substringAfter(':') != name) return@filter false
    val ns = if (':' in tag) "xmlns:${tag.substringBefore(':')}" else "xmlns"
    generateSequence(child) { it.parent() }.firstOrNull { it.hasAttr(ns) }?.attr(ns) == "DAV:"
}
