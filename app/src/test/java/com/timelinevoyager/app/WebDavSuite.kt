// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.ExportFormat
import com.timelinevoyager.app.data.PointRepository
import com.timelinevoyager.app.data.WebDavConfig
import com.timelinevoyager.app.data.WebDavSyncStorage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** 使用本机最小 WebDAV 模拟服务验证 PROPFIND / MKCOL / PUT / GET / DELETE 与 Basic Auth。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebDavSuite {
    private class FakeDavServer : AutoCloseable {
        private val server = ServerSocket(0)
        private val running = AtomicBoolean(true)
        val files = ConcurrentHashMap<String, ByteArray>()
        val dirs = CopyOnWriteArraySet<String>().apply { add("/") }
        private val expectedAuth = "Basic " + Base64.getEncoder().encodeToString("user:pass".toByteArray())

        val url: String get() = "http://127.0.0.1:${server.localPort}/dav/"

        private val worker = thread(isDaemon = true, name = "fake-webdav") {
            while (running.get()) {
                try {
                    server.accept().use { handle(it) }
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }

        private fun handle(socket: Socket) {
            val input = socket.getInputStream().buffered()
            val requestLine = readLine(input) ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val rawTarget = parts[1].substringBefore('?')
            val headers = HashMap<String, String>()
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) break
                val idx = line.indexOf(':')
                if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val body = ByteArray(length)
            var read = 0
            while (read < length) {
                val n = input.read(body, read, length - read)
                if (n < 0) break
                read += n
            }
            val out = ByteArrayOutputStream()
            if (headers["authorization"] != expectedAuth) {
                respond(socket, 401, "Unauthorized", "", ByteArray(0))
                return
            }
            val relative = decodePath(rawTarget.removePrefix("/dav").ifBlank { "/" })
            when (method) {
                "PROPFIND" -> {
                    val depth = headers["depth"] ?: "1"
                    if (relative in dirs) {
                        val xml = buildString {
                            append("""<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">""")
                            val entries = if (depth == "0") listOf(relative) else listOf(relative) + children(relative)
                            entries.forEach { path ->
                                val isDir = path in dirs
                                append(propResponse(path, isDir, files[path]?.size ?: 0))
                            }
                            append("</D:multistatus>")
                        }
                        respond(socket, 207, "Multi-Status", "application/xml; charset=utf-8", xml.toByteArray())
                    } else if (files.containsKey(relative)) {
                        val xml = """<?xml version="1.0" encoding="utf-8"?><D:multistatus xmlns:D="DAV:">${propResponse(relative, false, files[relative]!!.size)}</D:multistatus>"""
                        respond(socket, 207, "Multi-Status", "application/xml; charset=utf-8", xml.toByteArray())
                    } else respond(socket, 404, "Not Found", "text/plain", "missing".toByteArray())
                }
                "MKCOL" -> {
                    if (relative in dirs || files.containsKey(relative)) respond(socket, 405, "Method Not Allowed", "", ByteArray(0))
                    else if (parent(relative) !in dirs) respond(socket, 409, "Conflict", "", ByteArray(0))
                    else { dirs.add(relative); respond(socket, 201, "Created", "", ByteArray(0)) }
                }
                "PUT" -> {
                    if (parent(relative) !in dirs) respond(socket, 409, "Conflict", "", ByteArray(0))
                    else {
                        files[relative] = body.copyOf(read)
                        respond(socket, 201, "Created", "", ByteArray(0))
                    }
                }
                "GET" -> {
                    val data = files[relative]
                    if (data == null) respond(socket, 404, "Not Found", "text/plain", "missing".toByteArray())
                    else respond(socket, 200, "OK", "application/octet-stream", data)
                }
                "DELETE" -> {
                    val existed = files.remove(relative) != null || dirs.remove(relative)
                    if (existed) respond(socket, 204, "No Content", "", ByteArray(0))
                    else respond(socket, 404, "Not Found", "", ByteArray(0))
                }
                else -> respond(socket, 405, "Method Not Allowed", "", ByteArray(0))
            }
            out.reset()
        }

        private fun propResponse(path: String, isDir: Boolean, size: Int): String {
            val href = if (path == "/") "/dav/" else "/dav" + encodePath(path) + if (isDir) "/" else ""
            val display = if (path == "/") "dav" else path.substringAfterLast('/')
            val rt = if (isDir) "<D:resourcetype><D:collection/></D:resourcetype>" else "<D:resourcetype/>"
            return "<D:response><D:href>$href</D:href><D:propstat><D:prop>$rt" +
                "<D:getcontentlength>$size</D:getcontentlength>" +
                "<D:getlastmodified>Wed, 31 Dec 2025 08:00:00 GMT</D:getlastmodified>" +
                "<D:displayname>$display</D:displayname>" +
                "</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>"
        }

        private fun children(dir: String): List<String> {
            val prefix = if (dir == "/") "/" else "$dir/"
            return (dirs + files.keys).filter { it != dir && it.startsWith(prefix) && !it.removePrefix(prefix).contains('/') }
        }

        private fun parent(path: String): String {
            val idx = path.trimEnd('/').lastIndexOf('/')
            return if (idx <= 0) "/" else path.substring(0, idx)
        }

        private fun encodePath(path: String): String =
            path.split('/').filter { it.isNotEmpty() }.joinToString("/", prefix = "/") {
                URLEncoder.encode(it, "UTF-8").replace("+", "%20")
            }

        private fun decodePath(raw: String): String {
            val decoded = URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8")
            val clean = decoded.replace(Regex("/+"), "/").trimEnd('/')
            return if (clean.isBlank()) "/" else if (clean.startsWith("/")) clean else "/$clean"
        }

        private fun readLine(input: InputStream): String? {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0) return if (out.size() == 0) null else out.toString("UTF-8")
                if (b == '\n'.code) return out.toString("UTF-8").trimEnd('\r')
                out.write(b)
            }
        }

        private fun respond(socket: Socket, code: Int, reason: String, mime: String, body: ByteArray) {
            val head = buildString {
                append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
                if (mime.isNotEmpty()) append("Content-Type: ").append(mime).append("\r\n")
                append("Content-Length: ").append(body.size).append("\r\n")
                append("Connection: close\r\n\r\n")
            }.toByteArray(Charsets.UTF_8)
            socket.getOutputStream().use { out ->
                out.write(head)
                out.write(body)
                out.flush()
            }
        }

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            worker.join(2000)
        }
    }

    @Test fun webDavRoundTripAndDirectoryListing() {
        val server = FakeDavServer()
        try {
            val storage = WebDavSyncStorage(WebDavConfig(server.url, "user", "pass"))
            storage.testConnection()
            val root = storage.folder("/")!!
            assertTrue(root.exists)
            assertTrue(root.isDirectory)
            val trek = root.createDirectory("TimelineVoyager")
            assertNotNull(trek)
            assertTrue(trek!!.exists)
            val file = trek.createFile("application/json", "点位 a.json")!!
            file.openOutput().use { it.write("hello-webdav".toByteArray()) }
            assertTrue(file.exists)
            assertEquals("hello-webdav", file.openInput().buffered().use { it.readBytes().toString(Charsets.UTF_8) })
            assertNull(trek.createFile("application/json", "点位 a.json"))
            val listed = trek.listFiles()
            assertEquals(1, listed.size)
            assertEquals("点位 a.json", listed[0].name)
            assertNotNull(root.createDirectory("Empty"))
            val dirs = storage.listEntries("/").filter { it.isDirectory }.map { it.path }.toSet()
            assertTrue(dirs.contains("/TimelineVoyager"))
            assertTrue(dirs.contains("/Empty"))
            assertFalse(dirs.contains("/"))
            assertTrue(file.delete())
            assertEquals(0, trek.listFiles().size)
        } finally {
            server.close()
        }
    }

    @Test fun wrongPasswordFailsWithClearMessage() {
        val server = FakeDavServer()
        try {
            val storage = WebDavSyncStorage(WebDavConfig(server.url, "user", "wrong"))
            try {
                storage.testConnection()
                fail("expected auth failure")
            } catch (e: Exception) {
                assertTrue(e.message.orEmpty().contains("认证失败"))
            }
        } finally {
            server.close()
        }
    }
    @Test fun scheduledExportAndImportRoundTripOverWebDav() {
        val context: Context = ApplicationProvider.getApplicationContext()
        context.deleteDatabase("tv_native.db")
        context.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val repo = PointRepository(context)
        val pts = listOf(
            com.timelinevoyager.app.data.TrackPoint(29.5, 106.5, 1_760_000_000_000L, null, 5.0, 300.0, 1.5, com.timelinevoyager.app.data.KIND_TRACK, "seg1", null),
            com.timelinevoyager.app.data.TrackPoint(29.501, 106.501, 1_760_000_005_000L, null, 5.0, 300.0, 1.5, com.timelinevoyager.app.data.KIND_TRACK, "seg1", null),
            com.timelinevoyager.app.data.TrackPoint(29.502, 106.502, 1_760_000_010_000L, null, 5.0, 300.0, 1.5, com.timelinevoyager.app.data.KIND_TRACK, "seg1", null)
        )
        assertEquals(3, repo.merge(pts, "t").added)
        repo.settings.localExportFormat = ExportFormat.JSON
        repo.settings.localExportFolderUri = "/"
        repo.settings.localExportFolderName = "WebDAV 根目录"
        val server = FakeDavServer()
        try {
            val storage = WebDavSyncStorage(WebDavConfig(server.url, "user", "pass"))
            val exported = LocalAutoSync.exportNow(context, repo, storage, 1_760_000_100_000L)
            assertTrue(exported.message, exported.ok)
            val backupKey = server.files.keys.firstOrNull { it.startsWith("/TimelinevoyagerBackup/TimelineVoyager-backup-") && it.endsWith(".json") }
            assertNotNull("云端应生成 /TimelineVoyagerBackup/TimelineVoyager-backup-*.json", backupKey)
            val backupBytes = server.files[backupKey!!]!!
            assertTrue(String(backupBytes, Charsets.UTF_8).contains("\"timelinevoyager-backup\""))
            // 临时文件不应残留
            assertFalse(server.files.keys.any { it.endsWith(".part") })

            // 将备份放入独立导入目录，模拟云端导入计划全量恢复
            server.dirs.add("/import")
            server.files["/import/backup.json"] = backupBytes
            repo.clearAll()
            assertEquals(0, repo.countAll())
            repo.settings.localImportMode = LocalAutoSync.IMPORT_MODE_FULL
            repo.settings.localImportFolderUri = "/import"
            repo.settings.localImportFolderName = "云端导入"
            val imported = LocalAutoSync.importNow(context, repo, storage = storage)
            assertTrue(imported.message, imported.ok)
            assertEquals(3, repo.countAll())
        } finally {
            server.close()
        }
    }

}
