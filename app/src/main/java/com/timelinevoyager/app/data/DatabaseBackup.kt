// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import com.timelinevoyager.app.diagnostics.AppLog
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * SQLite 一致性备份：
 * - 在全局数据操作锁内先执行 WAL checkpoint(TRUNCATE)，避免主库文件与 WAL 分离；
 * - 复制后重新打开备份执行 PRAGMA integrity_check，并核对 user_version 与 points 记录数；
 * - 写入 SHA-256 校验文件；任何一步失败都会删除临时文件并抛出异常，调用方必须中止迁移/替换。
 */
object DatabaseBackup {
    private const val KEEP_COUNT = 6
    const val DB_NAME = "tv_native.db"

    fun backup(context: Context, tag: String): File? = DataOperationLock.withLock {
        val dbFile = context.getDatabasePath(DB_NAME)
        if (!dbFile.isFile || dbFile.length() <= 0L) return@withLock null
        val dir = File(context.filesDir, "db_backups")
        if (dir.exists() && !dir.isDirectory) throw IOException("数据库备份目录不可用：${dir.path}")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("无法创建数据库备份目录：${dir.path}")
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val target = File(dir, "$DB_NAME-$tag-$stamp.db")
        val tmp = File(dir, target.name + ".tmp")
        val sourceMeta = readDbMeta(dbFile, writable = true)
        try {
            dbFile.inputStream().use { input ->
                FileOutputStream(tmp).use { output ->
                    input.copyTo(output, 64 * 1024)
                    output.flush()
                    runCatching { output.fd.sync() }
                }
            }
            val size = tmp.length()
            if (size <= 0L || size != dbFile.length()) throw IOException("备份大小不一致")
            val backupMeta = readDbMeta(tmp, writable = false)
            if (backupMeta.version != sourceMeta.version) {
                throw IOException("备份版本不一致：源 v${sourceMeta.version} / 备份 v${backupMeta.version}")
            }
            if (backupMeta.count != sourceMeta.count) {
                throw IOException("备份记录数不一致：源 ${sourceMeta.count} / 备份 ${backupMeta.count}")
            }
            if (target.exists()) target.delete()
            if (!tmp.renameTo(target)) throw IOException("备份文件重命名失败")
            val checksum = sha256File(target)
            File(target.path + ".sha256").writeText(checksum)
            prune(dir, keep = target)
            AppLog.i("Backup", "数据库备份完成并校验: ${target.name} ($size bytes, points=${backupMeta.count}, integrity=ok)")
            return@withLock target
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            AppLog.e("Backup", "数据库备份失败", t)
            throw IOException("数据库备份失败：${t.message ?: "未知错误"}", t)
        }
    }

    private data class DbMeta(val version: Int, val count: Int)

    private fun readDbMeta(file: File, writable: Boolean): DbMeta {
        var db: SQLiteDatabase? = null
        try {
            val flags = if (writable) SQLiteDatabase.OPEN_READWRITE else SQLiteDatabase.OPEN_READONLY
            db = SQLiteDatabase.openDatabase(file.path, null, flags)
            if (writable) {
                db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c ->
                    if (c.moveToFirst() && c.getInt(0) != 0) throw IOException("WAL checkpoint 失败，数据库可能正在写入")
                }
            }
            val integrity = db.rawQuery("PRAGMA integrity_check", null).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
            if (integrity != "ok") throw IOException("SQLite integrity_check 失败：${integrity ?: "无结果"}")
            val version = db.version
            val count = try {
                db.rawQuery("SELECT COUNT(*) FROM points", null).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
            } catch (_: Throwable) { 0 }
            return DbMeta(version, count)
        } catch (t: Throwable) {
            if (t is IOException) throw t
            throw IOException("校验数据库失败：${t.message ?: "未知错误"}", t)
        } finally {
            runCatching { db?.close() }
        }
    }

    private fun sha256File(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun prune(dir: File, keep: File) {
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith("$DB_NAME-") && f.name.endsWith(".db") }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name }) ?: return
        var kept = 0
        for (f in files) {
            if (f.absolutePath == keep.absolutePath) { kept++; continue }
            if (kept < KEEP_COUNT) kept++ else {
                runCatching { f.delete() }
                runCatching { File(f.path + ".sha256").delete() }
            }
        }
    }

    fun list(context: Context): List<File> {
        val dir = File(context.filesDir, "db_backups")
        return dir.listFiles { f -> f.isFile && f.name.endsWith(".db") }
            ?.sortedByDescending { it.name } ?: emptyList()
    }
}