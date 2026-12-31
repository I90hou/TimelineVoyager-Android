// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.data

import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.FilterInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.xml.parsers.DocumentBuilderFactory

data class WebDavConfig(
    val baseUrl: String,
    val username: String = "",
    val password: String = ""
) {
    val isConfigured: Boolean get() = baseUrl.isNotBlank()
}

data class WebDavEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long = 0L,
    val modified: Long = 0L
)

class WebDavException(message: String, cause: Throwable? = null, val httpCode: Int? = null) : IOException(message, cause)

/**
 * 最小 WebDAV 客户端与 [SyncStorage] 适配：
 * - 使用 Basic Auth；账号口令只保存在本机 SharedPreferences；
 * - 支持 PROPFIND / MKCOL / PUT / GET / DELETE；
 * - 目录 URI 统一使用相对于服务器地址的绝对路径（例如 /TimelineVoyager/import），
 *   以便同一套 LocalAutoSync 定时导入/导出逻辑复用于本地 SAF 与 WebDAV。
 */
class WebDavSyncStorage(
    private val config: WebDavConfig,
    private val cacheDir: File? = null
) : SyncStorage {
    private val baseUri: URI = runCatching { URI(config.baseUrl.trim().trimEnd('/')) }.getOrElse {
        throw WebDavException("WebDAV 地址格式无效")
    }.also { uri ->
        val scheme = uri.scheme?.lowercase()
        if ((scheme != "http" && scheme != "https") || uri.host.isNullOrBlank()) {
            throw WebDavException("WebDAV 地址需以 http:// 或 https:// 开头")
        }
    }
    private val basePath: String = (baseUri.rawPath ?: "").trimEnd('/')

    override fun folder(uri: String): SyncFolder = WebDavFolder(normalizePath(uri))

    fun testConnection() {
        propfind("/", "0")
    }

    /** 列出指定路径下的全部直接子项（文件与目录），供管理目录浏览与同步使用。 */
    fun listEntries(path: String): List<WebDavEntry> {
        val normalized = normalizePath(path)
        val doc = propfind(normalized, "1")
        val base = urlFor(normalized, collection = true).toString()
        val self = positiveUrlPath(urlFor(normalized, collection = true))
        val result = ArrayList<WebDavEntry>()
        val responses = elements(doc, "response")
        for (node in responses) {
            val response = node as? Element ?: continue
            val href = firstText(response, "href").orEmpty().trim()
            if (href.isBlank()) continue
            val resolved = runCatching { URL(URL(base), href) }.getOrNull() ?: continue
            val decodedPath = decodeUrlPath(resolved.path)
            val relative = toRelativePath(decodedPath)
            if (relative == self || relative == normalized) continue
            val display = firstText(response, "displayname")
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: relative.substringAfterLast('/').ifBlank { relative }
            val resourceType = elements(response, "resourcetype").firstOrNull() as? Element
            val isDir = resourceType != null && elements(resourceType, "collection").isNotEmpty()
            val size = firstText(response, "getcontentlength")?.trim()?.toLongOrNull() ?: 0L
            val modified = parseHttpDate(firstText(response, "getlastmodified")?.trim())
            result.add(WebDavEntry(display, relative, isDir, size, modified))
        }
        return result
    }

    private inner class WebDavFolder(private val path: String) : SyncFolder {
        override val uri: String get() = path
        override val name: String get() = if (path == "/") "/" else path.substringAfterLast('/')
        override val exists: Boolean
            get() = try {
                propfind(path, "0", collection = true)
                true
            } catch (t: WebDavException) {
                if (t.httpCode == 404) false else throw t
            }
        override val isDirectory: Boolean get() = exists
        override val canWrite: Boolean get() = exists
        override val preferDirectWrite: Boolean get() = true

        override fun listFiles(): List<SyncFile> =
            listEntries(path).asSequence().filter { !it.isDirectory }.map { entry ->
                WebDavFile(entry.path, entry.name, entry.size, entry.modified)
            }.toList()

        override fun findFile(name: String): SyncFile? =
            listEntries(path).firstOrNull { !it.isDirectory && it.name == name }?.let { entry ->
                WebDavFile(entry.path, entry.name, entry.size, entry.modified)
            }

        override fun findDirectory(name: String): SyncFolder? =
            listEntries(path).firstOrNull { it.isDirectory && it.name == name }?.let { WebDavFolder(it.path) }

        override fun createDirectory(name: String): SyncFolder? {
            val target = childPath(path, name)
            val existing = try {
                propfind(target, "0")
                true
            } catch (t: WebDavException) {
                if (t.httpCode == 404) false else throw t
            }
            if (existing) return WebDavFolder(target)
            val code = executeNoBody("MKCOL", target, collection = true).first
            if (code == 201 || code == 200 || code == 204 || code == 405) return WebDavFolder(target)
            throw WebDavException("创建云端目录失败（HTTP $code）")
        }

        override fun createFile(mime: String, name: String): SyncFile? {
            val target = childPath(path, name)
            val exists = try {
                propfind(target, "0", collection = false)
                true
            } catch (t: WebDavException) {
                if (t.httpCode == 404) false else throw t
            }
            if (exists) return null
            val code = putBytes(target, ByteArray(0), mime)
            if (code !in 200..299) throw WebDavException("创建云端文件失败（HTTP $code）")
            return WebDavFile(target, name, 0L, System.currentTimeMillis())
        }
    }

    private inner class WebDavFile(
        private val path: String,
        override val name: String,
        private var cachedSize: Long,
        private var cachedModified: Long
    ) : SyncFile {
        override val uri: String get() = path
        override val size: Long get() = cachedSize
        override val modified: Long get() = cachedModified
        override val exists: Boolean
            get() = try {
                propfind(path, "0", collection = false)
                true
            } catch (t: WebDavException) {
                if (t.httpCode == 404) false else throw t
            }

        override fun canWrite(): Boolean = true

        override fun openInput(): InputStream {
            val head = sendRequest("GET", path)
            if (head.code !in 200..299) {
                val err = readLimited(head, 500)
                head.close()
                throw davError(head.code, err, "读取云端文件")
            }
            val decoded = decodedBody(head)
            return object : FilterInputStream(decoded) {
                override fun close() {
                    try { super.close() } finally { head.close() }
                }
            }
        }

        override fun openOutput(): OutputStream {
            val dir = cacheDir ?: File(System.getProperty("java.io.tmpdir") ?: "/tmp")
            val tmp = File.createTempFile("tv_dav_", ".tmp", dir)
            val raw = FileOutputStream(tmp)
            return object : OutputStream() {
                private var closed = false
                override fun write(b: Int) { raw.write(b) }
                override fun write(b: ByteArray, off: Int, len: Int) { raw.write(b, off, len) }
                override fun flush() { raw.flush() }
                override fun close() {
                    if (closed) return
                    closed = true
                    try {
                        raw.flush()
                        raw.close()
                        val code = putFile(path, tmp, "application/octet-stream")
                        if (code !in 200..299) throw WebDavException("上传云端文件失败（HTTP $code）")
                        cachedSize = tmp.length()
                        cachedModified = System.currentTimeMillis()
                    } finally {
                        runCatching { tmp.delete() }
                    }
                }
            }
        }

        override fun delete(): Boolean {
            val code = executeNoBody("DELETE", path).first
            return code in 200..299 || code == 404
        }
    }

    private fun propfind(path: String, depth: String, collection: Boolean = true): Document {
        val body = """<?xml version="1.0" encoding="utf-8"?>
<d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/><d:displayname/></d:prop></d:propfind>""".toByteArray(StandardCharsets.UTF_8)
        val head = sendRequest(
            method = "PROPFIND", path = path, collection = collection, depth = depth,
            contentType = "application/xml; charset=utf-8", contentLength = body.size.toLong()
        ) { out -> out.write(body) }
        val text = readLimited(head, 4 * 1024 * 1024)
        head.close()
        if (head.code !in 200..299) throw davError(head.code, text, "访问云端目录")
        if (text.isBlank()) throw WebDavException("WebDAV 服务器返回了空响应")
        return parseXml(text)
    }

    private fun parseXml(xml: String): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
            isExpandEntityReferences = false
        }
        return try {
            factory.newDocumentBuilder().parse(xml.byteInputStream(StandardCharsets.UTF_8))
        } catch (t: Throwable) {
            throw WebDavException("无法解析 WebDAV 目录响应", t)
        }
    }

    private fun putBytes(path: String, bytes: ByteArray, mime: String): Int {
        val head = sendRequest("PUT", path, contentType = mime, contentLength = bytes.size.toLong()) { out -> out.write(bytes) }
        val code = head.code
        val err = if (code in 200..299) "" else readLimited(head, 500)
        head.close()
        if (code !in 200..299) throw davError(code, err, "上传云端文件")
        return code
    }

    private fun putFile(path: String, file: File, mime: String): Int {
        val head = sendRequest("PUT", path, contentType = mime, contentLength = file.length()) { out ->
            file.inputStream().use { input -> input.copyTo(out, 64 * 1024) }
        }
        val code = head.code
        val err = if (code in 200..299) "" else readLimited(head, 500)
        head.close()
        if (code !in 200..299) throw davError(code, err, "上传云端文件")
        return code
    }

    private fun executeNoBody(method: String, path: String, collection: Boolean = false, depth: String? = null): Pair<Int, String> {
        val head = sendRequest(method, path, collection = collection, depth = depth)
        val code = head.code
        val err = if (code in 200..299) "" else readLimited(head, 500)
        head.close()
        if (code !in 200..299 && code != 404 && code != 405) throw davError(code, err, "执行 WebDAV 操作")
        return code to err
    }

    private class HttpHead(
        val code: Int,
        val headers: Map<String, String>,
        val input: InputStream,
        private val socket: Socket
    ) {
        fun close() {
            runCatching { input.close() }
            runCatching { socket.close() }
        }
    }

    /**
     * 原生轻量 HTTP/1.1 客户端。Java/Android 的 HttpURLConnection 不允许 PROPFIND 等 WebDAV 方法，
     * 因此直接使用 Socket（HTTPS 通过 SSLSocket 并启用主机名校验）发送请求。
     */
    private fun sendRequest(
        method: String,
        path: String,
        collection: Boolean = false,
        depth: String? = null,
        contentType: String? = null,
        contentLength: Long? = null,
        writeBody: ((OutputStream) -> Unit)? = null
    ): HttpHead {
        val url = urlFor(path, collection)
        val socket = openSocket(url)
        try {
            val target = url.file.ifBlank { "/" }
            val defaultPort = if (url.protocol.equals("https", true)) 443 else 80
            val hostHeader = buildString {
                append(url.host)
                if (url.port > 0 && url.port != defaultPort) append(':').append(url.port)
            }
            val header = buildString {
                append(method).append(' ').append(target).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("User-Agent: TimelineVoyager/1.0 (Android)\r\n")
                append("Accept: */*\r\n")
                append("Accept-Encoding: identity\r\n")
                append("Connection: close\r\n")
                if (depth != null) append("Depth: ").append(depth).append("\r\n")
                if (contentType != null) append("Content-Type: ").append(contentType).append("\r\n")
                val len = contentLength ?: if (writeBody != null) 0L else null
                if (len != null) append("Content-Length: ").append(len).append("\r\n")
                if (config.username.isNotEmpty() || config.password.isNotEmpty()) {
                    val token = Base64.getEncoder().encodeToString("${config.username}:${config.password}".toByteArray(StandardCharsets.UTF_8))
                    append("Authorization: Basic ").append(token).append("\r\n")
                }
                append("\r\n")
            }.toByteArray(StandardCharsets.UTF_8)
            val out = socket.getOutputStream().buffered()
            out.write(header)
            if (writeBody != null) {
                writeBody(out)
            }
            out.flush()

            val input = socket.getInputStream().buffered()
            val statusLine = readHttpLine(input) ?: throw WebDavException("WebDAV 服务器无响应")
            val parts = statusLine.split(" ", limit = 3)
            val code = parts.getOrNull(1)?.toIntOrNull() ?: throw WebDavException("WebDAV 响应格式无效")
            val headers = HashMap<String, String>()
            while (true) {
                val line = readHttpLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            return HttpHead(code, headers, input, socket)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            if (t is WebDavException) throw t
            throw when (t) {
                is UnknownHostException -> WebDavException("无法连接 WebDAV 服务器（域名无法解析）", t)
                is SocketTimeoutException -> WebDavException("连接 WebDAV 服务器超时", t)
                is SSLException -> WebDavException("WebDAV HTTPS 证书校验失败", t)
                is IOException -> WebDavException("无法连接 WebDAV 服务器", t)
                else -> t
            }
        }
    }

    private fun openSocket(url: URL): Socket {
        val host = url.host
        val https = url.protocol.equals("https", true)
        val port = if (url.port > 0) url.port else if (https) 443 else 80
        val plain = Socket()
        try {
            plain.tcpNoDelay = true
            plain.connect(InetSocketAddress(host, port), 15_000)
            plain.soTimeout = 90_000
            if (!https) return plain
            val ssl = SSLContext.getDefault().socketFactory.createSocket(plain, host, port, true) as SSLSocket
            ssl.soTimeout = 90_000
            val params = ssl.sslParameters
            params.endpointIdentificationAlgorithm = "HTTPS"
            ssl.sslParameters = params
            ssl.startHandshake()
            return ssl
        } catch (t: Throwable) {
            runCatching { plain.close() }
            throw t
        }
    }

    private fun readHttpLine(input: InputStream): String? {
        val out = java.io.ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (out.size() == 0) null else out.toString("UTF-8")
            if (b == '\n'.code) return out.toString("UTF-8").trimEnd('\r')
            out.write(b)
            if (out.size() > 16 * 1024) throw WebDavException("WebDAV 响应头过长")
        }
    }

    private fun decodedBody(head: HttpHead): InputStream {
        val te = head.headers["transfer-encoding"]?.lowercase().orEmpty()
        if (te.contains("chunked")) return ChunkedInputStream(head.input)
        val len = head.headers["content-length"]?.trim()?.toLongOrNull()
        if (len != null && len >= 0) return LimitedInputStream(head.input, len)
        return head.input
    }

    private fun readLimited(head: HttpHead, limit: Int): String {
        val stream = decodedBody(head)
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        try {
            var total = 0
            while (total < limit) {
                val n = stream.read(buf, 0, minOf(buf.size, limit - total))
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
            }
        } catch (_: Throwable) {
            // 读取错误响应体失败不应掩盖真正的 HTTP 状态
        }
        return out.toString("UTF-8")
    }

    private class LimitedInputStream(input: InputStream, private var remaining: Long) : FilterInputStream(input) {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = super.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining <= 0) return -1
            val n = super.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }
    }

    private class ChunkedInputStream(private val src: InputStream) : InputStream() {
        private var remaining = 0L
        private var eof = false

        private fun nextChunk(): Boolean {
            if (eof) return false
            val line = readLineStatic(src) ?: run { eof = true; return false }
            val size = line.substringBefore(';').trim().toLongOrNull(16) ?: run {
                eof = true
                return false
            }
            if (size == 0L) {
                while (true) {
                    val trailer = readLineStatic(src) ?: break
                    if (trailer.isEmpty()) break
                }
                eof = true
                return false
            }
            remaining = size
            return true
        }

        private fun consumeCrlf() {
            src.mark(2)
            val a = src.read()
            val b = src.read()
            if (!(a == '\r'.code && b == '\n'.code)) src.reset()
        }

        override fun read(): Int {
            if (remaining == 0L && !nextChunk()) return -1
            val b = src.read()
            if (b < 0) return -1
            remaining--
            if (remaining == 0L) consumeCrlf()
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (remaining == 0L && !nextChunk()) return -1
            val want = minOf(len.toLong(), remaining).toInt()
            val n = src.read(b, off, want)
            if (n < 0) return -1
            remaining -= n
            if (remaining == 0L) consumeCrlf()
            return n
        }

        companion object {
            private fun readLineStatic(input: InputStream): String? {
                val out = java.io.ByteArrayOutputStream()
                while (true) {
                    val b = input.read()
                    if (b < 0) return if (out.size() == 0) null else out.toString("UTF-8")
                    if (b == '\n'.code) return out.toString("UTF-8").trimEnd('\r')
                    out.write(b)
                }
            }
        }
    }

    private fun davError(code: Int, body: String?, action: String): WebDavException = when (code) {
        401 -> WebDavException("WebDAV 认证失败（用户名或密码错误）", httpCode = 401)
        403 -> WebDavException("WebDAV 没有访问权限（HTTP 403）", httpCode = 403)
        404 -> WebDavException("WebDAV 路径不存在（HTTP 404）", httpCode = 404)
        409 -> WebDavException("WebDAV 父目录不存在（HTTP 409）", httpCode = 409)
        423 -> WebDavException("WebDAV 文件被锁定（HTTP 423）", httpCode = 423)
        507 -> WebDavException("WebDAV 云端存储空间不足（HTTP 507）", httpCode = 507)
        else -> {
            val brief = body?.trim()?.takeIf { it.isNotBlank() }?.take(160)
            val msg = buildString {
                append(action).append("失败（HTTP ").append(code).append("）")
                if (brief != null) append("：").append(brief.replace(Regex("\\s+"), " "))
            }
            WebDavException(msg, httpCode = code)
        }
    }

    private fun urlFor(path: String, collection: Boolean): URL {
        val normalized = normalizePath(path)
        val encoded = encodePath(normalized)
        val suffix = if (collection && !encoded.endsWith("/")) "$encoded/" else encoded
        val prefix = buildString {
            append(baseUri.scheme).append("://").append(baseUri.rawAuthority)
            append(basePath)
        }
        val full = prefix + suffix
        return runCatching { URL(full) }.getOrElse { throw WebDavException("WebDAV 地址无效") }
    }

    private fun normalizePath(raw: String): String {
        val cleaned = raw.trim().replace('\\', '/')
        if (cleaned.isBlank() || cleaned == "/") return "/"
        val withSlash = if (cleaned.startsWith("/")) cleaned else "/$cleaned"
        val collapsed = withSlash.replace(Regex("/+"), "/").trimEnd('/')
        return if (collapsed.isBlank()) "/" else collapsed
    }

    private fun childPath(parent: String, name: String): String =
        if (parent == "/") normalizePath("/$name") else normalizePath("$parent/$name")

    private fun encodePath(path: String): String {
        if (path == "/") return "/"
        return path.split('/').filter { it.isNotEmpty() }.joinToString(separator = "/", prefix = "/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }
    }

    private fun decodeUrlPath(path: String): String =
        runCatching { URLDecoder.decode(path.replace("+", "%2B"), "UTF-8") }.getOrDefault(path)

    private fun positiveUrlPath(url: URL): String = toRelativePath(decodeUrlPath(url.path))

    private fun toRelativePath(decodedPath: String): String {
        var p = decodedPath.replace(Regex("/+"), "/").trimEnd('/')
        if (p.isEmpty()) p = "/"
        val bp = basePath.trimEnd('/')
        val relative = if (bp.isNotEmpty() && (p == bp || p.startsWith("$bp/"))) {
            p.removePrefix(bp).ifBlank { "/" }
        } else p.ifBlank { "/" }
        return normalizePath(relative)
    }

    private fun parseHttpDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return runCatching {
            ZonedDateTime.parse(raw.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
        }.getOrDefault(0L)
    }

    private fun elements(parent: org.w3c.dom.Node, localName: String): List<org.w3c.dom.Node> {
        val nsList = when (parent) {
            is Element -> parent.getElementsByTagNameNS("*", localName)
            is Document -> parent.getElementsByTagNameNS("*", localName)
            else -> null
        }
        val result = ArrayList<org.w3c.dom.Node>()
        if (nsList != null) for (i in 0 until nsList.length) result.add(nsList.item(i))
        if (result.isNotEmpty()) return result
        val plain = when (parent) {
            is Element -> parent.getElementsByTagName(localName)
            is Document -> parent.getElementsByTagName(localName)
            else -> null
        }
        if (plain != null) for (i in 0 until plain.length) result.add(plain.item(i))
        return result
    }

    private fun firstText(parent: org.w3c.dom.Node, localName: String): String? {
        val list = elements(parent, localName)
        return list.firstOrNull()?.textContent
    }
}
