// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.data

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** 统一的最小文件访问抽象：生产环境走 SAF，本地测试走临时目录实现。 */
interface SyncFolder {
    val uri: String
    val name: String?
    val exists: Boolean
    val isDirectory: Boolean
    val canWrite: Boolean
    /** 云端目标每次生成唯一新文件名时可直接写入正式文件，避免“先传临时文件再整份重传”；失败由调用方删除。 */
    val preferDirectWrite: Boolean get() = false
    fun listFiles(): List<SyncFile>
    fun findFile(name: String): SyncFile?
    fun findDirectory(name: String): SyncFolder?
    fun createDirectory(name: String): SyncFolder?
    fun createFile(mime: String, name: String): SyncFile?
}

interface SyncFile {
    val uri: String
    val name: String
    val size: Long
    val modified: Long
    val exists: Boolean
    fun canWrite(): Boolean
    fun openInput(): InputStream
    fun openOutput(): OutputStream
    fun delete(): Boolean
}

interface SyncStorage {
    fun folder(uri: String): SyncFolder?
}

class SafSyncStorage(private val context: Context) : SyncStorage {
    override fun folder(uri: String): SyncFolder? {
        val doc = runCatching { DocumentFile.fromTreeUri(context, Uri.parse(uri)) }.getOrNull() ?: return null
        return SafFolder(doc)
    }

    private inner class SafFolder(private val doc: DocumentFile) : SyncFolder {
        override val uri: String get() = doc.uri.toString()
        override val name: String? get() = doc.name
        override val exists: Boolean get() = doc.exists()
        override val isDirectory: Boolean get() = doc.isDirectory
        override val canWrite: Boolean get() = doc.canWrite()

        override fun listFiles(): List<SyncFile> = doc.listFiles().filter { it.isFile }.map { SafFile(it) }

        override fun findFile(name: String): SyncFile? = doc.findFile(name)?.takeIf { it.isFile }?.let { SafFile(it) }
        override fun findDirectory(name: String): SyncFolder? = doc.findFile(name)?.takeIf { it.isDirectory }?.let { SafFolder(it) }

        override fun createDirectory(name: String): SyncFolder? = doc.createDirectory(name)?.let { SafFolder(it) }

        override fun createFile(mime: String, name: String): SyncFile? = doc.createFile(mime, name)?.let { SafFile(it) }
    }

    private inner class SafFile(private val doc: DocumentFile) : SyncFile {
        override val uri: String get() = doc.uri.toString()
        override val name: String get() = doc.name ?: ""
        override val size: Long get() = doc.length()
        override val modified: Long get() = doc.lastModified()
        override val exists: Boolean get() = doc.exists()
        override fun canWrite(): Boolean = doc.canWrite()
        override fun openInput(): InputStream =
            context.contentResolver.openInputStream(doc.uri) ?: throw IOException("无法读取文件：$name")
        override fun openOutput(): OutputStream =
            context.contentResolver.openOutputStream(doc.uri, "wt") ?: throw IOException("无法写入文件：$name")
        override fun delete(): Boolean = doc.delete()
    }
}

/**
 * 临时目录实现，用于自动化测试模拟 SAF；支持注入写入失败/中断以验证数据安全路径。
 */
class FileSyncStorage(private val root: File) : SyncStorage {
    var failWrites: Boolean = false
    var failAfterBytes: Long = -1L

    init {
        root.mkdirs()
    }

    fun uriFor(dir: File): String = dir.toURI().toString()

    override fun folder(uri: String): SyncFolder? {
        val path = try {
            if (uri.startsWith("file:")) File(java.net.URI(uri)) else File(uri)
        } catch (_: Throwable) { return null }
        val rootPath = root.canonicalFile
        val target = runCatching { path.canonicalFile }.getOrNull() ?: return null
        if (target != rootPath && !target.path.startsWith(rootPath.path + File.separator)) return null
        return FileFolder(target)
    }

    private inner class FileFolder(private val dir: File) : SyncFolder {
        override val uri: String get() = dir.toURI().toString()
        override val name: String get() = dir.name
        override val exists: Boolean get() = dir.isDirectory
        override val isDirectory: Boolean get() = dir.isDirectory
        override val canWrite: Boolean get() = dir.isDirectory && dir.canWrite()
        override fun listFiles(): List<SyncFile> = dir.listFiles()?.filter { it.isFile }?.map { FileFile(it) } ?: emptyList()
        override fun findFile(name: String): SyncFile? = File(dir, name).takeIf { it.isFile }?.let { FileFile(it) }
        override fun findDirectory(name: String): SyncFolder? = File(dir, name).takeIf { it.isDirectory }?.let { FileFolder(it) }
        override fun createDirectory(name: String): SyncFolder? {
            val d = File(dir, name)
            if (d.exists()) return if (d.isDirectory) FileFolder(d) else null
            return if (d.mkdirs()) FileFolder(d) else null
        }
        override fun createFile(mime: String, name: String): SyncFile? {
            val f = File(dir, name)
            if (f.exists()) return null
            return try { f.createNewFile(); FileFile(f) } catch (_: Throwable) { null }
        }
    }

    private inner class FileFile(private val file: File) : SyncFile {
        override val uri: String get() = file.toURI().toString()
        override val name: String get() = file.name
        override val size: Long get() = file.length()
        override val modified: Long get() = file.lastModified()
        override val exists: Boolean get() = file.isFile
        override fun canWrite(): Boolean = file.canWrite()
        override fun openInput(): InputStream = file.inputStream()
        override fun openOutput(): OutputStream {
            if (failWrites) throw IOException("模拟写入失败：存储空间不足")
            val delegate = FileOutputStream(file)
            return object : OutputStream() {
                private var written = 0L
                override fun write(b: Int) {
                    if (failAfterBytes >= 0 && written >= failAfterBytes) throw IOException("模拟写入中断")
                    delegate.write(b); written++
                }
                override fun write(b: ByteArray, off: Int, len: Int) {
                    if (failAfterBytes >= 0 && written + len > failAfterBytes) {
                        val allow = (failAfterBytes - written).toInt().coerceAtLeast(0)
                        if (allow > 0) { delegate.write(b, off, allow); written += allow }
                        delegate.flush()
                        throw IOException("模拟磁盘已满")
                    }
                    delegate.write(b, off, len); written += len
                }
                override fun flush() { delegate.flush() }
                override fun close() { delegate.close() }
            }
        }
        override fun delete(): Boolean = file.delete()
    }
}