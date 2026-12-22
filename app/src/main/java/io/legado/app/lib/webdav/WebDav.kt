package io.legado.app.lib.webdav

import android.net.Uri
import io.legado.app.constant.AppLog
import io.legado.app.exception.NoStackTraceException
import io.legado.app.help.http.newCallResponse
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.http.text
import io.legado.app.model.analyzeRule.AnalyzeUrl
import io.legado.app.model.analyzeRule.CustomUrl
import io.legado.app.utils.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers.IO
import kotlinx.coroutines.withContext
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.intellij.lang.annotations.Language
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.MalformedURLException
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

@Suppress("unused", "MemberVisibilityCanBePrivate")
open class WebDav(
    val path: String,
    val authorization: Authorization
) {
    companion object {

        fun fromPath(path: String): WebDav {
            val id = AnalyzeUrl(path).serverID ?: throw WebDavException("没有serverID")
            val authorization = Authorization(id)
            return WebDav(path, authorization)
        }

        private val versions = DavVersionCache<Version>()

        // 指定返回哪些属性
        @Language("xml")
        private const val DIR =
            """<?xml version="1.0"?>
            <a:propfind xmlns:a="DAV:">
                <a:prop>
                    <a:displayname/>
                    <a:resourcetype/>
                    <a:getcontentlength/>
                    <a:creationdate/>
                    <a:getlastmodified/>
                    %s
                </a:prop>
            </a:propfind>"""

        @Language("xml")
        private const val EXISTS =
            """<?xml version="1.0"?>
            <propfind xmlns="DAV:">
               <prop>
                  <resourcetype />
               </prop>
            </propfind>"""

        private const val DEFAULT_CONTENT_TYPE = "application/octet-stream"
    }


    private val url: URL = URL(CustomUrl(path).getUrl())
    private val httpUrl: String? by lazy {
        val raw = url.toString()
            .replace("davs://", "https://")
            .replace("dav://", "http://")
        return@lazy kotlin.runCatching {
            URLEncoder.encode(raw, "UTF-8")
                .replace("+", "%20")
                .replace("%3A", ":")
                .replace("%2F", "/")
        }.getOrNull()
    }
    private val webDavClient by lazy {
        val authInterceptor = Interceptor { chain ->
            var request = chain.request()
            if (request.url.host.equals(host, true)) {
                request = request
                    .newBuilder()
                    .header(authorization.name, authorization.data)
                    .build()
            }
            try {
                chain.proceed(request)
            } finally {
                // Also invalidate on a lost PUT response: the server may have committed it.
                if (chain.connection() == null && (request.method == "PUT" || request.method == "DELETE")) {
                    httpUrl?.let { versions.invalidate(authorization, it) }
                }
            }
        }
        okHttpClient.newBuilder().run {
            callTimeout(0, TimeUnit.SECONDS)
            interceptors().add(0, authInterceptor)
            addNetworkInterceptor(authInterceptor)
            build()
        }
    }
    val host: String? get() = url.host

    /** Only a real 404 permits creation. Never treat a failed GET as an empty file. */
    internal data class Version(val json: String, val etag: String?, val modified: String?)

    private suspend inline fun <T> davRequest(block: () -> T): T = try {
        block()
    } catch (_: IOException) {
        error("WebDAV 网络连接失败，请检查网络或服务器")
    }

    internal suspend fun readVersion(): Version? = davRequest {
        val target = requireNotNull(httpUrl)
        val snapshot = versions.snapshot(authorization, target)
        val cached = snapshot.value
        webDavClient.newCallResponse {
            url(target)
            header("Cache-Control", "no-cache")
            // Last-Modified has only second precision; it cannot validate a fast-changing position.
            cached?.etag?.let { header("If-None-Match", it) }
        }.use {
            when (it.code) {
                404 -> {
                    versions.invalidate(authorization, target)
                    null
                }
                304 -> {
                    check(cached != null && versions.isCurrent(authorization, target, snapshot) &&
                        (it.header("ETag") ?: cached.etag) == cached.etag) {
                        "无法核对 WebDAV 缓存版本"
                    }
                    cached
                }
                200 -> {
                    val body = requireNotNull(it.body)
                    check(!body.source().request(64 * 1024L + 1)) { "云端进度文件过大" }
                    val version = Version(body.string(), it.header("ETag"), it.header("Last-Modified"))
                    versions.store(target, snapshot, version.takeIf { v -> DavProtocol.strongETag(v.etag) != null })
                    version
                }
                else -> throw DavHttpFailure(it.code)
            }
        }
    }

    internal suspend fun writeVersion(json: String, old: Version?) = davRequest {
        val target = requireNotNull(httpUrl)
        val (key, value) = DavProtocol.writeCondition(old != null, old?.etag, old?.modified)
        webDavClient.newCallResponse {
            url(target)
            header(key, value)
            put(json.toRequestBody("application/json".toMediaType()))
        }.use { if (it.code !in listOf(200, 201, 204)) throw DavHttpFailure(it.code) }
    }

    /**
     * 获取当前url文件信息
     */
    @Throws(WebDavException::class)
    suspend fun getWebDavFile(): WebDavFile? {
        return propFindResponse(depth = 0)?.let {
            parseBody(it).firstOrNull()
        }
    }

    /**
     * 列出当前路径下的文件
     * @return 文件列表
     */
    @Throws(WebDavException::class)
    suspend fun listFiles(): List<WebDavFile> {
        propFindResponse()?.let { body ->
            return parseBody(body).filter {
                it.path != path
            }
        }
        return emptyList()
    }

    /**
     * @param propsList 指定列出文件的哪些属性
     */
    @Throws(WebDavException::class)
    private suspend fun propFindResponse(
        propsList: List<String> = emptyList(),
        depth: Int = 1
    ): String? {
        val requestProps = StringBuilder()
        for (p in propsList) {
            requestProps.append("<a:").append(p).append("/>\n")
        }
        val requestPropsStr: String = if (requestProps.toString().isEmpty()) {
            DIR.replace("%s", "")
        } else {
            String.format(DIR, requestProps.toString() + "\n")
        }
        val url = checkNotNull(httpUrl) { "WebDAV 目录地址无效" }
        return webDavClient.newCallResponse {
            url(url)
            addHeader("Depth", depth.toString())
            // 添加RequestBody对象，可以只返回的属性。如果设为null，则会返回全部属性
            // 注意：尽量手动指定需要返回的属性。若返回全部属性，可能后由于Prop.java里没有该属性名，而崩溃。
            val requestBody = requestPropsStr.toRequestBody("text/plain".toMediaType())
            method("PROPFIND", requestBody)
        }.use {
            if (!it.isSuccessful) throw DavHttpFailure(it.code)
            it.body?.text() ?: error("WebDAV 未返回目录")
        }
    }

    /**
     * 解析webDav返回的xml
     */
    private fun parseBody(s: String): List<WebDavFile> {
        val list = ArrayList<WebDavFile>()
        val document = kotlin.runCatching {
            Jsoup.parse(s, Parser.xmlParser())
        }.getOrElse {
            Jsoup.parse(s)
        }
        val ns = document.findNSPrefix("DAV:")
        // Also accept the default DAV namespace (no explicit d: prefix).
        fun org.jsoup.nodes.Element.dav(tag: String) =
            if (ns.isEmpty()) getElementsByTag(tag) else findNS(tag, ns)
        check(document.dav("multistatus").isNotEmpty()) { "无效的 WebDAV 目录响应" }
        val elements = document.dav("response")
        val urlStr = httpUrl ?: return list
        val baseUrl = NetworkUtils.getBaseUrl(urlStr)
        for (element in elements) {
            //依然是优化支持 caddy 自建的 WebDav ，其目录后缀都为“/”, 所以删除“/”的判定，不然无法获取该目录项
            val href = element.dav("href").firstOrNull()?.text()?.replace("+", "%2B") ?: continue
            val webDavFile: WebDav
            try {
                val hrefDecode = URLDecoder.decode(href, "UTF-8")
                val fileName = hrefDecode.removeSuffix("/").substringAfterLast("/")
                val urlName = hrefDecode.ifEmpty {
                    url.file.replace("/", "")
                }
                val displayName = element
                    .dav("displayname")
                    .firstOrNull()?.text()?.takeIf { it.isNotEmpty() } ?: fileName
                val contentType = element
                    .dav("getcontenttype")
                    .firstOrNull()?.text().orEmpty()
                val resourceType = element
                    .dav("resourcetype")
                    .firstOrNull()?.html()?.trim().orEmpty()
                val size = kotlin.runCatching {
                    element.dav("getcontentlength")
                        .firstOrNull()?.text()?.toLong() ?: 0
                }.getOrDefault(0)
                val lastModify = DavProtocol.modifiedMillis(element.dav("getlastmodified").firstOrNull()?.text()) ?: 0L
                val fullURL = NetworkUtils.getAbsoluteURL(baseUrl, hrefDecode)
                webDavFile = WebDavFile(
                    fullURL,
                    authorization,
                    displayName = displayName,
                    urlName = urlName,
                    size = size,
                    contentType = contentType,
                    resourceType = resourceType,
                    lastModify = lastModify
                )
                list.add(webDavFile)
            } catch (e: MalformedURLException) {
                e.printOnDebug()
            } catch (e: IllegalArgumentException) {
                // A single malformed href must not hide all later files in the collection.
                e.printOnDebug()
            }
        }
        return list
    }

    /**
     * 文件是否存在
     */
    suspend fun exists(): Boolean = davRequest {
        webDavClient.newCallResponse {
            url(requireNotNull(httpUrl))
            header("Depth", "0")
            method("PROPFIND", EXISTS.toRequestBody("application/xml".toMediaType()))
        }.use {
            when (it.code) {
                207 -> true
                200 -> {
                    // Login redirects can end on an HTML page with HTTP 200.
                    check(it.body?.string()?.contains("multistatus", ignoreCase = true) == true) {
                        "未收到 WebDAV 目录，请检查服务器地址和登录状态"
                    }
                    true
                }
                404 -> false
                else -> throw DavHttpFailure(it.code)
            }
        }
    }

    /**
     * 检查用户名密码是否有效
     */
    suspend fun check(): Boolean = try {
        exists()
        true // a missing folder is not an authentication failure
    } catch (e: DavHttpFailure) {
        if (e.code == 401 || e.code == 403) false else throw e
    }

    internal suspend fun ensureDirectory() = davRequest {
        if (exists()) return@davRequest
        val status = webDavClient.newCallResponse {
            url(requireNotNull(httpUrl))
            method("MKCOL", null)
        }.use { it.code }
        // Another device may have created it between PROPFIND and MKCOL.
        if (status !in listOf(200, 201, 204) && !(status == 405 && exists())) throw DavHttpFailure(status)
    }

    /**
     * 根据自己的URL，在远程处创建对应的文件夹
     * @return 是否创建成功
     */
    suspend fun makeAsDir(): Boolean = try {
        ensureDirectory()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLog.put("WebDAV 创建目录失败：${e.localizedMessage}")
        false
    }

    /**
     * 下载到本地
     * @param savedPath       本地的完整路径，包括最后的文件名
     * @param replaceExisting 是否替换本地的同名文件
     */
    @Throws(WebDavException::class)
    suspend fun downloadTo(savedPath: String, replaceExisting: Boolean) {
        val file = File(savedPath)
        if (file.exists() && !replaceExisting) {
            return
        }
        downloadInputStream().use { byteStream ->
            FileOutputStream(file).use {
                byteStream.copyTo(it)
            }
        }
    }

    /**
     * 下载文件,返回ByteArray
     */
    @Throws(WebDavException::class)
    suspend fun download(): ByteArray {
        return downloadInputStream().use {
            it.readBytes()
        }
    }

    /**
     * 上传文件
     */
    @Throws(WebDavException::class)
    suspend fun upload(localPath: String, contentType: String = DEFAULT_CONTENT_TYPE) {
        upload(File(localPath), contentType)
    }

    @Throws(WebDavException::class)
    suspend fun upload(file: File, contentType: String = DEFAULT_CONTENT_TYPE) {
        kotlin.runCatching {
            withContext(IO) {
                if (!file.exists()) throw WebDavException("文件不存在")
                // 务必注意RequestBody不要嵌套，不然上传时内容可能会被追加多余的文件信息
                val fileBody = file.asRequestBody(contentType.toMediaType())
                val url = httpUrl ?: throw WebDavException("url不能为空")
                webDavClient.newCallResponse {
                    url(url)
                    put(fileBody)
                }.use {
                    checkResult(it)
                }
            }
        }.onFailure {
            AppLog.put("WebDav上传失败\n${it.localizedMessage}", it)
            throw WebDavException("WebDav上传失败\n${it.localizedMessage}")
        }
    }

    @Throws(WebDavException::class)
    suspend fun upload(byteArray: ByteArray, contentType: String = DEFAULT_CONTENT_TYPE) {
        // 务必注意RequestBody不要嵌套，不然上传时内容可能会被追加多余的文件信息
        kotlin.runCatching {
            withContext(IO) {
                val fileBody = byteArray.toRequestBody(contentType.toMediaType())
                val url = httpUrl ?: throw NoStackTraceException("url不能为空")
                webDavClient.newCallResponse {
                    url(url)
                    put(fileBody)
                }.use {
                    checkResult(it)
                }
            }
        }.onFailure {
            AppLog.put("WebDav上传失败\n${it.localizedMessage}", it)
            throw WebDavException("WebDav上传失败\n${it.localizedMessage}")
        }
    }

    @Throws(WebDavException::class)
    suspend fun upload(uri: Uri, contentType: String = DEFAULT_CONTENT_TYPE) {
        // 务必注意RequestBody不要嵌套，不然上传时内容可能会被追加多余的文件信息
        kotlin.runCatching {
            withContext(IO) {
                val fileBody = uri.toRequestBody(contentType.toMediaType())
                val url = httpUrl ?: throw NoStackTraceException("url不能为空")
                webDavClient.newCallResponse {
                    url(url)
                    put(fileBody)
                }.use {
                    checkResult(it)
                }
            }
        }.onFailure {
            AppLog.put("WebDav上传失败\n${it.localizedMessage}", it)
            throw WebDavException("WebDav上传失败\n${it.localizedMessage}")
        }
    }

    @Throws(WebDavException::class)
    suspend fun downloadInputStream(): InputStream {
        val url = httpUrl ?: throw WebDavException("WebDav下载出错\nurl为空")
        val byteStream = webDavClient.newCallResponse {
            url(url)
        }.apply {
            checkResult(this)
        }.body?.byteStream()
        return byteStream ?: throw WebDavException("WebDav下载出错\nNull Exception")
    }

    /**
     * 移除文件/文件夹
     */
    suspend fun delete(): Boolean {
        val url = httpUrl ?: return false
        //防止报错
        return kotlin.runCatching {
            webDavClient.newCallResponse {
                url(url)
                method("DELETE", null)
            }.use {
                checkResult(it)
            }
        }.onFailure {
            AppLog.put("WebDav删除失败\n${it.localizedMessage}", it)
        }.isSuccess
    }

    /**
     * 检测返回结果是否正确
     */
    private fun checkResult(response: Response) {
        if (!response.isSuccessful) {
            val body = response.body?.string()
            if (response.code == 401) {
                val headers = response.headers("WWW-Authenticate")
                val supportBasicAuth = headers.any {
                    it.startsWith("Basic", ignoreCase = true)
                }
                if (headers.isNotEmpty() && !supportBasicAuth) {
                    AppLog.put("服务器不支持BasicAuth认证")
                }
            }

            if (response.message.isNotBlank() || body.isNullOrBlank()) {
                throw WebDavException("${url}\n${response.code}:${response.message}")
            }
            val document = Jsoup.parse(body)
            val exception = document.getElementsByTag("s:exception").firstOrNull()?.text()
            val message = document.getElementsByTag("s:message").firstOrNull()?.text()
            if (exception == "ObjectNotFound") {
                throw ObjectNotFoundException(
                    message ?: "$path doesn't exist. code:${response.code}"
                )
            }
            throw WebDavException(message ?: "未知错误 code:${response.code}")
        }
    }

}
