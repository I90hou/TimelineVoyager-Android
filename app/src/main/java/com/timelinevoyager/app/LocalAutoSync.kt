// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.documentfile.provider.DocumentFile
import com.timelinevoyager.app.data.BackupDocument
import com.timelinevoyager.app.data.BackupFormat
import com.timelinevoyager.app.data.BackupMetadata
import com.timelinevoyager.app.data.BackupPreview
import com.timelinevoyager.app.data.ConfigBackup
import com.timelinevoyager.app.data.DataOperationLock
import com.timelinevoyager.app.data.DatabaseBackup
import com.timelinevoyager.app.data.ExportFormat
import com.timelinevoyager.app.data.Importers
import com.timelinevoyager.app.data.ParseOutcome
import com.timelinevoyager.app.data.PointRepository
import com.timelinevoyager.app.data.SOURCE_FOLDER
import com.timelinevoyager.app.data.SafSyncStorage
import com.timelinevoyager.app.data.SyncFile
import com.timelinevoyager.app.data.SyncFolder
import com.timelinevoyager.app.data.SyncStorage
import com.timelinevoyager.app.data.WebDavSyncStorage
import com.timelinevoyager.app.diagnostics.AppLog
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

data class LocalTaskResult(
    val ok: Boolean,
    val changed: Boolean,
    val count: Int,
    val result: String,
    val message: String
)

data class BackupInspection(
    val ok: Boolean,
    val preview: BackupPreview?,
    val error: String
)

/**
 * 本地 SAF 文件夹的定时/手动导入与导出。
 * 备份采用完整快照：每次备份生成独立完整 JSON v2 文件（含 recordCount 与 SHA-256），
 * 不再维护内部增量链，因此旧备份文件被删除、移动或目录变更不会导致后续备份静默漏点；
 * 旧版 v1/增量 JSON 文件仍可由 Importers 读取并通过“导入位置文件”合并。
 */
object LocalAutoSync {
    const val RESULT_SUCCESS = "SUCCESS"
    const val RESULT_UNCHANGED = "UNCHANGED"
    const val RESULT_FAILED = "FAILED"
    const val RESULT_EMPTY_SNAPSHOT = "EMPTY_SNAPSHOT"

    const val IMPORT_MODE_FULL = "full"
    const val IMPORT_MODE_INCREMENTAL = "incremental"

    const val BACKUP_SUBDIR_NAME = "TimelinevoyagerBackup"
    /** 旧版备份目录名：新备份不再写入，但保留为兼容标识。 */
    const val LEGACY_BACKUP_SUBDIR_NAME = "TimelinevoyagerBackup"

    private const val MAX_IMPORT_BYTES = 160L * 1024 * 1024
    private val SUPPORTED_IMPORT_EXT = listOf(".gpx", ".kml", ".tcx", ".json", ".geojson", ".csv")

    private data class CachedFile(val file: File, val sha256: String, val size: Long)

    private data class AutoTarget(
        val storage: SyncStorage,
        val folder: String,
        val label: String,
        val webDav: Boolean
    )

    private fun resolveImportTarget(context: Context, s: com.timelinevoyager.app.data.SettingsStore, override: SyncStorage?): AutoTarget {
        if (override != null) {
            val uri = s.localImportFolderUri
            if (uri.isBlank()) throw IOException("尚未选择导入文件夹")
            return AutoTarget(override, uri, s.localImportFolderName, false)
        }
        if (s.localImportBackend == "webdav") {
            val config = s.webDavConfig()
            if (!config.isConfigured) throw IOException("尚未配置 WebDAV 连接")
            val path = s.webDavImportFolderPath
            if (path.isBlank()) throw IOException("尚未选择 WebDAV 导入目录")
            return AutoTarget(WebDavSyncStorage(config, context.cacheDir), path, "WebDAV $path", true)
        }
        val uri = s.localImportFolderUri
        if (uri.isBlank()) throw IOException("尚未选择导入文件夹")
        return AutoTarget(SafSyncStorage(context), uri, s.localImportFolderName, false)
    }

    private fun resolveExportTarget(context: Context, s: com.timelinevoyager.app.data.SettingsStore, override: SyncStorage?): AutoTarget {
        if (override != null) {
            val uri = s.localExportFolderUri
            if (uri.isBlank()) throw IOException("尚未选择导出文件夹")
            return AutoTarget(override, uri, s.localExportFolderName, false)
        }
        if (s.localExportBackend == "webdav") {
            val config = s.webDavConfig()
            if (!config.isConfigured) throw IOException("尚未配置 WebDAV 连接")
            val path = s.webDavExportFolderPath
            if (path.isBlank()) throw IOException("尚未选择 WebDAV 导出目录")
            return AutoTarget(WebDavSyncStorage(config, context.cacheDir), path, "WebDAV $path", true)
        }
        val uri = s.localExportFolderUri
        if (uri.isBlank()) throw IOException("尚未选择导出文件夹")
        return AutoTarget(SafSyncStorage(context), uri, s.localExportFolderName, false)
    }

    private fun uriLabel(context: Context, uri: Uri): String =
        displayName(context, uri).takeIf { it.isNotBlank() } ?: uri.toString()

    fun folderName(context: Context, uri: Uri): String {
        val tree = runCatching { DocumentFile.fromTreeUri(context, uri) }.getOrNull()
        tree?.name?.takeIf { it.isNotBlank() }?.let { return it }
        val raw = uri.lastPathSegment ?: return uri.toString()
        val decoded = Uri.decode(raw)
        return decoded.substringAfterLast('/').substringAfterLast(':').ifBlank { decoded }
    }

    /**
     * 定时/手动文件夹导入。整个流程持有 DataOperationLock。
     * 全量模式严格拒绝截断/部分损坏的文件、空快照默认保护；增量模式逐文件隔离错误，失败文件不阻塞后续文件。
     */
    fun importNow(
        context: Context,
        repo: PointRepository,
        allowEmptySnapshot: Boolean = false,
        storage: SyncStorage? = null
    ): LocalTaskResult = DataOperationLock.withLock {
        val s = repo.settings
        val startedAt = System.currentTimeMillis()
        s.localImportStartedAt = startedAt
        val mode = if (s.localImportMode == IMPORT_MODE_INCREMENTAL) IMPORT_MODE_INCREMENTAL else IMPORT_MODE_FULL
        val result = try {
            val target = resolveImportTarget(context, s, storage)
            val folder = target.storage.folder(target.folder)
                ?: throw IOException(if (target.webDav) "无法访问 WebDAV 导入目录，请检查连接或重新选择" else "无法访问导入文件夹，请重新选择")
            if (!folder.exists || !folder.isDirectory) {
                throw IOException(if (target.webDav) "WebDAV 导入目录不可用，请检查连接或重新选择" else "导入文件夹不可用，请重新选择")
            }
            AppLog.i("LocalImport", "开始定时导入 mode=$mode backend=${if (target.webDav) "webdav" else "local"} folder=${target.label}")
            val files = supportedFiles(folder)
            if (mode == IMPORT_MODE_INCREMENTAL) {
                importIncremental(context, repo, files)
            } else {
                importFull(context, repo, files, allowEmptySnapshot)
            }
        } catch (t: Throwable) {
            val msg = t.message ?: "未知错误"
            AppLog.w("LocalImport", "定时导入失败: $msg", t)
            LocalTaskResult(false, false, 0, RESULT_FAILED, msg)
        }
        val finishedAt = System.currentTimeMillis()
        s.localImportLastAt = finishedAt
        s.localImportLastResult = result.result
        s.localImportLastMessage = result.message
        AppLog.i(
            "LocalImport",
            "定时导入结束 result=${result.result} count=${result.count} " +
                "started=$startedAt finished=$finishedAt message=${result.message}"
        )
        result
    }

    /** 选择最新文件：优先使用应用 JSON 备份内部的 exportedAt；无法可靠区分最新文件时拒绝静默猜测。 */
    private fun chooseLatestFile(context: Context, files: List<SyncFile>): SyncFile {
        if (files.isEmpty()) throw IOException("文件夹中没有支持的轨迹文件，已保留本地数据")
        if (files.size == 1) return files[0]
        data class Candidate(val file: SyncFile, val time: Long?)
        val candidates = files.map { file ->
            var time: Long? = file.modified.takeIf { it > 0 }
            if (file.name.lowercase(Locale.US).endsWith(".json")) {
                val exported = readJsonBackupExportedAt(context, file)
                if (exported != null) time = exported
            }
            Candidate(file, time)
        }
        val usable = candidates.filter { it.time != null }
        if (usable.isEmpty()) {
            throw IOException("无法可靠确定最新文件（缺少有效时间戳），请在“导入位置文件”中手动选择")
        }
        val maxTime = usable.maxOf { it.time!! }
        val top = candidates.filter { it.time == maxTime }
        if (top.size != 1) {
            throw IOException("多个文件时间相同，无法可靠确定最新备份，请清理旧文件或手动选择导入")
        }
        return top[0].file
    }

    private fun readJsonBackupExportedAt(context: Context, file: SyncFile): Long? {
        return try {
            val text = file.openInput().buffered().use { input ->
                val buf = ByteArray(4096)
                val n = input.read(buf)
                if (n <= 0) "" else String(buf, 0, n, Charsets.UTF_8)
            }
            if (!text.contains("\"format\"") || !text.contains("timelinevoyager-backup")) return null
            val m = Regex("\"exportedAt\"\\s*:\\s*\"([^\"]+)\"").find(text) ?: return null
            try { Instant.parse(m.groupValues[1]).toEpochMilli() } catch (_: DateTimeParseException) { null }
        } catch (_: Throwable) { null }
    }

    private fun importFull(
        context: Context,
        repo: PointRepository,
        files: List<SyncFile>,
        allowEmptySnapshot: Boolean
    ): LocalTaskResult {
        if (files.isEmpty()) throw IOException("文件夹中没有支持的轨迹文件，已保留本地数据")
        val s = repo.settings
        val doc = chooseLatestFile(context, files)
        val name = doc.name.takeIf { it.isNotBlank() } ?: "import.dat"
        val cached = copyToCacheWithSha(context, doc, name)
        try {
            if (s.localImportSnapshotSha.isNotBlank() && s.localImportSnapshotSha == cached.sha256) {
                s.localImportLastFile = name
                AppLog.i("LocalImport", "全量文件未变化 file=$name sha=${cached.sha256.take(12)}")
                return LocalTaskResult(true, false, 0, RESULT_UNCHANGED, "文件未变化，跳过重复导入")
            }
            val outcome = cached.file.inputStream().buffered().use { input -> Importers.parseStreamOutcome(input, name) }
            val parsed = when (outcome) {
                is ParseOutcome.ParseError -> throw IOException("快照文件解析失败：${outcome.reason}")
                is ParseOutcome.ValidEmpty -> outcome.file
                is ParseOutcome.Success -> outcome.file
            }
            if (parsed.skipped > 0) {
                throw IOException("文件存在 ${parsed.skipped} 条无法解析的记录，不能作为完整快照替换本地数据")
            }
            val points = Importers.dedupWithinFile(parsed.points)
            val existing = repo.countAll()
            if (points.isEmpty() && existing > 0 && !allowEmptySnapshot) {
                s.localImportLastFile = name
                val msg = "文件是合法的空快照；为防误删，已保留本地 $existing 条旧数据，请手动确认是否清空"
                AppLog.w("LocalImport", "检测到空快照，等待用户确认 file=$name")
                return LocalTaskResult(false, false, 0, RESULT_EMPTY_SNAPSHOT, msg)
            }
            if (existing > 0) {
                DatabaseBackup.backup(context, "pre-folder-import")
                    ?: throw IOException("数据库备份失败，已取消本次替换")
            }
            val applied = repo.replaceAll(points, name)
            if (repo.countAll() != applied) throw IOException("替换后记录数校验失败，已保留安全备份")
            s.localImportSnapshotSha = cached.sha256
            s.localImportLastFile = name
            val message = when {
                points.isEmpty() && existing > 0 -> "空快照已确认并清空本地数据"
                points.isEmpty() -> "文件中没有可导入的位置数据"
                else -> "全量导入成功：$applied 条点位（文件完整性校验通过）"
            }
            AppLog.i("LocalImport", "全量导入完成 file=$name points=$applied sha=${cached.sha256.take(12)}")
            return LocalTaskResult(
                ok = true,
                changed = points.isNotEmpty() || existing > 0,
                count = applied,
                result = if (points.isEmpty() && existing == 0) RESULT_UNCHANGED else RESULT_SUCCESS,
                message = message
            )
        } finally {
            runCatching { cached.file.delete() }
        }
    }

    /** 增量：升序逐文件隔离处理；文件身份按 SHA-256 判定（大小/修改时间相同但内容不同会重新处理）。 */
    private fun importIncremental(
        context: Context,
        repo: PointRepository,
        files: List<SyncFile>
    ): LocalTaskResult {
        val s = repo.settings
        if (files.isEmpty()) {
            return LocalTaskResult(true, false, 0, RESULT_UNCHANGED, "文件夹中没有轨迹文件，已保留本地数据")
        }
        val processed = try { JSONObject(s.localImportProcessed) } catch (_: Throwable) { JSONObject() }
        val ordered = files.sortedWith(compareBy<SyncFile> { it.modified }.thenBy { it.name.lowercase(Locale.US) })
        var succeededFiles = 0
        var failedFiles = 0
        var skippedPreviously = 0
        var importedTotal = 0
        var partialSkipped = 0
        var lastFile = s.localImportLastFile
        val failures = ArrayList<String>()
        for (doc in ordered) {
            val name = doc.name.takeIf { it.isNotBlank() }
            if (name == null) { failedFiles++; failures.add("（缺少文件名）"); continue }
            var cached: CachedFile? = null
            try {
                cached = copyToCacheWithSha(context, doc, name)
                val prev = processed.optJSONObject(name)
                if (prev != null && prev.optString("sha256") == cached.sha256) {
                    if (prev.optString("status") == "failed") {
                        failedFiles++
                        skippedPreviously++
                        failures.add("$name（与此前失败内容相同，已跳过重试）")
                    } else {
                        skippedPreviously++
                    }
                    continue
                }
                val outcome = cached.file.inputStream().buffered().use { input -> Importers.parseStreamOutcome(input, name) }
                val parsed = when (outcome) {
                    is ParseOutcome.ParseError -> throw IOException(outcome.reason)
                    is ParseOutcome.ValidEmpty -> outcome.file
                    is ParseOutcome.Success -> outcome.file
                }
                val points = Importers.dedupWithinFile(parsed.points)
                val merge = repo.merge(
                    points,
                    name,
                    countFiles = 1,
                    sourceId = SOURCE_FOLDER,
                    skipExistingAcrossSources = true
                )
                processed.put(
                    name,
                    JSONObject()
                        .put("size", doc.size)
                        .put("lastModified", doc.modified)
                        .put("sha256", cached.sha256)
                        .put("status", "success")
                        .put("added", merge.added)
                        .put("skipped", parsed.skipped)
                        .put("processedAt", System.currentTimeMillis())
                )
                s.localImportProcessed = processed.toString()
                importedTotal += merge.added
                partialSkipped += parsed.skipped
                succeededFiles++
                lastFile = name
                AppLog.i("LocalImport", "增量文件导入 file=$name points=${points.size} added=${merge.added} skipped=${parsed.skipped} total=${repo.countAll()}")
            } catch (t: Throwable) {
                // 单文件失败隔离：记录失败原因与内容指纹，不阻塞后续文件，也不无限重试同一失败内容
                failedFiles++
                failures.add("$name：${t.message ?: "解析失败"}")
                val sha = cached?.sha256
                if (sha != null) {
                    processed.put(
                        name,
                        JSONObject()
                            .put("size", doc.size)
                            .put("lastModified", doc.modified)
                            .put("sha256", sha)
                            .put("status", "failed")
                            .put("error", t.message ?: "解析失败")
                            .put("processedAt", System.currentTimeMillis())
                    )
                    s.localImportProcessed = processed.toString()
                }
                AppLog.w("LocalImport", "增量文件失败，已跳过继续 file=$name: ${t.message}", t)
            } finally {
                cached?.let { runCatching { it.file.delete() } }
            }
        }
        if (lastFile.isNotBlank()) s.localImportLastFile = lastFile
        val failureText = if (failures.isEmpty()) "" else "；失败 " + failures.take(3).joinToString("；") + if (failures.size > 3) " 等 ${failures.size} 项" else ""
        val partialText = if (partialSkipped > 0) "；跳过无法解析记录 $partialSkipped 条（部分导入）" else ""
        val base = when {
            succeededFiles > 0 -> "增量导入：成功 $succeededFiles 个文件，新增 $importedTotal 个点位"
            failedFiles > 0 -> "增量导入未完成：$failedFiles 个文件失败"
            else -> "没有新的导出文件，跳过导入"
        }
        val message = buildString {
            append(base)
            if (skippedPreviously > 0) append("；已有 $skippedPreviously 个文件未变化或已失败")
            append(partialText)
            append(failureText)
        }
        val ok = failedFiles == 0
        return LocalTaskResult(
            ok = ok,
            changed = importedTotal > 0,
            count = importedTotal,
            result = if (!ok) RESULT_FAILED else if (importedTotal > 0 || succeededFiles > 0) RESULT_SUCCESS else RESULT_UNCHANGED,
            message = message
        )
    }

    private fun isTempName(name: String): Boolean =
        name.startsWith(".") || name.endsWith(".part") || name.endsWith(".tmp")

    private fun supportedFiles(folder: SyncFolder): List<SyncFile> {
        val all = folder.listFiles().filter { file ->
            !isTempName(file.name) && SUPPORTED_IMPORT_EXT.any { file.name.lowercase(Locale.US).endsWith(it) }
        }
        return all.sortedWith(
            compareByDescending<SyncFile> { it.modified }.thenByDescending { it.name.lowercase(Locale.US) }
        )
    }

    /** 读取到缓存临时文件并计算 SHA-256；读取期间文件大小或修改时间变化时延后下次处理。 */
    private fun copyToCacheWithSha(context: Context, doc: SyncFile, name: String): CachedFile {
        val beforeSize = doc.size
        val beforeModified = doc.modified
        val ext = name.substringAfterLast('.', "").takeIf { it.isNotBlank() } ?: "tmp"
        val tmp = File(context.cacheDir, "local_import_${System.nanoTime()}.$ext")
        try {
            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            doc.openInput().use { ins ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > MAX_IMPORT_BYTES) throw IOException("${name} 过大，已取消")
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                    }
                }
            }
            if (beforeSize > 0 && total != beforeSize) throw IOException("文件在读取期间发生变化，已延后到下次导入")
            if (beforeModified > 0 && doc.exists && doc.modified > 0 && doc.modified != beforeModified) {
                throw IOException("文件在读取期间发生变化，已延后到下次导入")
            }
            val sha = md.digest().joinToString("") { "%02x".format(it) }
            return CachedFile(tmp, sha, total)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            throw t
        }
    }

    /**
     * 定时/手动完整快照备份。流程：预处理/权限检查 → 写临时文件 → 回读校验 → 新建正式文件 → 复制 → 再校验 → 登记成功。
     * 任一失败删除临时/新建文件并保留全部旧备份；不再维护增量标记。
     */
    fun exportNow(
        context: Context,
        repo: PointRepository,
        storage: SyncStorage? = null,
        nowMs: Long = System.currentTimeMillis()
    ): LocalTaskResult = DataOperationLock.withLock {
        val s = repo.settings
        val startedAt = System.currentTimeMillis()
        s.localExportStartedAt = startedAt
        val backendWebDav = s.localExportBackend == "webdav"
        val format = s.localExportFormat.takeIf { it in ExportFormat.ALL } ?: ExportFormat.JSON
        val result = try {
            val target = resolveExportTarget(context, s, storage)
            val root = target.storage.folder(target.folder)
                ?: throw IOException(if (target.webDav) "无法访问 WebDAV 导出目录，请检查连接或重新选择" else "无法访问导出文件夹，请重新选择")
            if (!root.exists || !root.isDirectory) {
                throw IOException(if (target.webDav) "WebDAV 导出目录不可用，请检查连接或重新选择" else "导出文件夹不可用，请重新选择")
            }
            if (!root.canWrite) {
                throw IOException(if (target.webDav) "WebDAV 导出目录不可写，请检查账号权限" else "导出文件夹不可写，请重新选择")
            }
            val precheck = precheckExport(repo, format)
            if (precheck != null) {
                precheck
            } else {
                val backupDir = ensureBackupFolder(root)
                cleanupTempFiles(backupDir)
                val desiredName = uniqueBackupName(backupDir, format, nowMs)
                AppLog.i("LocalExport", "开始完整快照备份 format=$format backend=${if (target.webDav) "webdav" else "local"} target=$BACKUP_SUBDIR_NAME/$desiredName")
                writeNewBackupFile(context, repo, backupDir, desiredName, format).copy(
                    message = "已导出 ${ExportFormat.label(format)} 完整快照：${repo.countAll()} 条记录，回读校验通过（$BACKUP_SUBDIR_NAME/$desiredName）"
                )
            }
        } catch (t: Throwable) {
            val msg = t.message ?: "未知错误"
            AppLog.w("LocalExport", "定时备份失败: $msg", t)
            LocalTaskResult(false, false, 0, RESULT_FAILED, msg)
        }
        val finishedAt = System.currentTimeMillis()
        if (backendWebDav && !result.ok) s.webDavStatus = "disconnected"
        s.localExportLastAt = finishedAt
        s.localExportLastResult = result.result
        s.localExportLastMessage = result.message
        AppLog.i("LocalExport", "定时备份结束 result=${result.result} count=${result.count} format=$format started=$startedAt finished=$finishedAt message=${result.message}")
        result
    }

    private fun cleanupTempFiles(backupDir: SyncFolder) {
        for (f in backupDir.listFiles()) {
            if (f.name.startsWith(".tv-") && (f.name.endsWith(".part") || f.name.endsWith(".tmp"))) {
                AppLog.i("LocalExport", "清理遗留临时文件 ${f.name}")
                runCatching { f.delete() }
            }
        }
    }

    private fun writeNewBackupFile(
        context: Context,
        repo: PointRepository,
        backupDir: SyncFolder,
        desiredName: String,
        format: String
    ): LocalTaskResult {
        val expected = repo.countAll()
        if (expected <= 0) return LocalTaskResult(true, false, 0, RESULT_UNCHANGED, "没有可导出的点位")
        if (backupDir.preferDirectWrite) {
            // WebDAV 每次备份都是唯一新文件名：直接上传正式文件，校验失败再删除，避免一份数据多次往返。
            val target = backupDir.createFile(ExportFormat.mime(format), desiredName)
                ?: throw IOException("无法创建正式备份文件（不覆盖已有文件）")
            try {
                val written = target.openOutput().use { out ->
                    repo.export(format, out, onlyNew = false)
                }
                if (written.count != expected) throw IOException("导出记录数不一致：期望 $expected，实际 ${written.count}")
                verifyExportFile(target, format, expected)
                AppLog.i("LocalExport", "云端完整快照写入并校验成功 file=${target.name} points=$expected")
                return LocalTaskResult(
                    ok = true,
                    changed = true,
                    count = expected,
                    result = RESULT_SUCCESS,
                    message = "已导出 ${ExportFormat.label(format)} 完整快照：$expected 条记录"
                )
            } catch (t: Throwable) {
                runCatching { target.delete() }
                throw IOException("写入备份失败（旧备份已保留）：${t.message ?: "未知错误"}", t)
            }
        }
        val tmpName = ".tv-$desiredName.part"
        val tmp = backupDir.createFile(ExportFormat.mime(format), tmpName)
            ?: throw IOException("无法创建临时备份文件")
        var final: SyncFile? = null
        try {
            val written = tmp.openOutput().use { out ->
                repo.export(format, out, onlyNew = false)
            }
            if (written.count != expected) throw IOException("导出记录数不一致：期望 $expected，实际 ${written.count}")
            verifyExportFile(tmp, format, expected)
            val target = backupDir.createFile(ExportFormat.mime(format), desiredName)
                ?: throw IOException("无法创建正式备份文件（不覆盖已有文件）")
            final = target
            tmp.openInput().use { input ->
                target.openOutput().use { out ->
                    input.copyTo(out, 64 * 1024)
                    out.flush()
                    if (out is java.io.FileOutputStream) runCatching { out.fd.sync() }
                }
            }
            verifyExportFile(target, format, expected)
            runCatching { tmp.delete() }
            AppLog.i("LocalExport", "完整快照写入并校验成功 file=${target.name} points=$expected")
            return LocalTaskResult(
                ok = true,
                changed = true,
                count = expected,
                result = RESULT_SUCCESS,
                message = "已导出 ${ExportFormat.label(format)} 完整快照：$expected 条记录"
            )
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            final?.let { runCatching { it.delete() } }
            throw IOException("写入备份失败（旧备份已保留）：${t.message ?: "未知错误"}", t)
        }
    }

    private fun verifyExportFile(file: SyncFile, format: String, expected: Int) {
        val outcome = file.openInput().buffered().use { input ->
            Importers.parseStreamOutcome(input, "verify.${ExportFormat.extension(format)}")
        }
        when (outcome) {
            is ParseOutcome.ParseError -> throw IOException("备份回读校验失败：${outcome.reason}")
            is ParseOutcome.ValidEmpty -> throw IOException("备份回读校验失败：文件为空")
            is ParseOutcome.Success -> {
                if (outcome.file.skipped > 0) throw IOException("备份回读发现 ${outcome.file.skipped} 条记录异常")
                if (outcome.file.points.size != expected) {
                    throw IOException("备份回读记录数不一致：期望 $expected，实际 ${outcome.file.points.size}")
                }
                if (format == ExportFormat.JSON) {
                    val meta = outcome.file.metadata
                    if (meta == null || meta.version < BackupFormat.CHECKSUM_VERSION || !meta.checksumVerified) {
                        throw IOException("JSON 备份摘要校验未通过")
                    }
                    if (meta.scope != BackupFormat.FULL) throw IOException("备份 scope 不是完整快照")
                }
            }
        }
    }

    /** 手动导出：先生成到缓存临时文件并校验，再写入用户选择的 URI，最后回读校验；不更新定时任务状态。 */
    /**
     * 手动导出：位置数据与配置数据都选时，只让用户选择一个文件夹，
     * 在同一文件夹内生成两个独立文件（TimelineVoyager-location-* 与 TimelineVoyager-config-*）。
     */
    fun exportManualToFolder(
        context: Context,
        repo: PointRepository,
        treeUri: Uri,
        format: String,
        stamp: String
    ): LocalTaskResult = DataOperationLock.withLock {
        try {
            val folder = SafSyncStorage(context).folder(treeUri.toString())
                ?: throw IOException("无法访问所选文件夹，请重新选择")
            if (!folder.exists || !folder.isDirectory) throw IOException("所选文件夹不可用，请重新选择")
            if (!folder.canWrite) throw IOException("所选文件夹不可写，请重新选择")
            val locExt = ExportFormat.extension(format)
            val locName = uniqueManualName(folder, "TimelineVoyager-location-$stamp.$locExt")
            val locFile = folder.createFile(ExportFormat.mime(format), locName)
                ?: throw IOException("无法在所选文件夹中创建位置数据文件")
            val locResult = exportToUri(context, repo, Uri.parse(locFile.uri), format, ExportFormat.MODE_FULL)
            if (!locResult.ok) {
                runCatching { locFile.delete() }
                return@withLock LocalTaskResult(false, false, 0, RESULT_FAILED, "位置数据导出失败：${locResult.message}")
            }
            val configName = uniqueManualName(folder, "TimelineVoyager-config-$stamp.json")
            val configFile = folder.createFile("application/json", configName)
                ?: run {
                    runCatching { locFile.delete() }
                    return@withLock LocalTaskResult(false, false, 0, RESULT_FAILED, "无法在所选文件夹中创建配置数据文件")
                }
            val configResult = exportConfigToUri(context, repo, Uri.parse(configFile.uri))
            if (!configResult.ok) {
                runCatching { configFile.delete() }
                return@withLock LocalTaskResult(
                    false, false, 0, RESULT_FAILED,
                    "位置数据已导出（${locFile.name}），但配置数据导出失败：${configResult.message}"
                )
            }
            val message = "已导出到所选文件夹：${locFile.name}、${configFile.name}"
            AppLog.i("ManualExport", "文件夹导出成功 location=${locFile.name} config=${configFile.name} count=${locResult.count} fences=${configResult.count}")
            LocalTaskResult(true, true, locResult.count, RESULT_SUCCESS, message)
        } catch (t: Throwable) {
            val msg = t.message ?: "未知错误"
            AppLog.w("ManualExport", "文件夹导出失败: $msg", t)
            LocalTaskResult(false, false, 0, RESULT_FAILED, msg)
        }
    }

    private fun uniqueManualName(folder: SyncFolder, name: String): String {
        var candidate = name
        var index = 2
        while (folder.findFile(candidate)?.exists == true) {
            val dot = name.lastIndexOf('.')
            candidate = if (dot > 0) name.substring(0, dot) + "-$index" + name.substring(dot) else "$name-$index"
            index++
        }
        return candidate
    }

    fun exportToUri(
        context: Context,
        repo: PointRepository,
        uri: Uri,
        format: String,
        mode: String
    ): LocalTaskResult = DataOperationLock.withLock {
        try {
            val precheck = precheckExport(repo, format)
            if (precheck != null) return@withLock precheck
            AppLog.i("ManualExport", "开始手动导出 format=$format mode=full file=${uriLabel(context, uri)}")
            val result = writeExportToUri(context, repo, uri, format)
            AppLog.i("ManualExport", "手动导出结束 result=${result.result} count=${result.count} message=${result.message}")
            result
        } catch (t: Throwable) {
            val msg = t.message ?: "未知错误"
            AppLog.w("ManualExport", "手动导出失败: $msg", t)
            LocalTaskResult(false, false, 0, RESULT_FAILED, msg)
        }
    }

    /** 手动导出配置数据（独立 JSON 文件；不含位置点与任何 WebDAV 凭据）。 */
    fun exportConfigToUri(
        context: Context,
        repo: PointRepository,
        uri: Uri
    ): LocalTaskResult = DataOperationLock.withLock {
        try {
            val fences = repo.geofencesForExport()
            val json = ConfigBackup.build(repo.settings, fences)
            if (!ConfigBackup.verify(json)) throw IOException("配置数据生成校验失败")
            val bytes = json.toString(2).toByteArray(Charsets.UTF_8)
            val out = context.contentResolver.openOutputStream(uri, "wt")
                ?: throw IOException("无法写入导出文件")
            out.use { os ->
                os.write(bytes)
                os.flush()
                if (os is FileOutputStream) runCatching { os.fd.sync() }
            }
            val readBack = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IOException("无法回读配置导出文件")
            if (!readBack.contentEquals(bytes)) throw IOException("配置数据回读校验失败")
            val text = readBack.toString(Charsets.UTF_8)
            if (!ConfigBackup.verifyText(text)) throw IOException("配置数据完整性校验失败")
            val fenceCount = ConfigBackup.geofenceCount(json)
            AppLog.i("ManualExport", "配置数据导出成功 fences=$fenceCount bytes=${bytes.size} file=${uriLabel(context, uri)}")
            LocalTaskResult(
                ok = true,
                changed = true,
                count = fenceCount,
                result = RESULT_SUCCESS,
                message = "已导出配置数据：应用设置与 $fenceCount 个地理围栏（回读校验通过）"
            )
        } catch (t: Throwable) {
            val msg = t.message ?: "未知错误"
            AppLog.w("ManualExport", "配置数据导出失败: $msg", t)
            LocalTaskResult(false, false, 0, RESULT_FAILED, msg)
        }
    }

    private fun precheckExport(repo: PointRepository, format: String): LocalTaskResult? {
        if (format !in ExportFormat.ALL) throw IOException("不支持的导出格式：$format")
        if (repo.countAll() <= 0) return LocalTaskResult(true, false, 0, RESULT_UNCHANGED, "没有可导出的点位")
        return null
    }

    private fun writeExportToUri(
        context: Context,
        repo: PointRepository,
        uri: Uri,
        format: String
    ): LocalTaskResult {
        val expected = repo.countAll()
        val ext = ExportFormat.extension(format)
        val tmp = File(context.cacheDir, "tv_export_${System.nanoTime()}.$ext")
        try {
            val written = tmp.outputStream().use { out -> repo.export(format, out, onlyNew = false) }
            if (written.count <= 0) return LocalTaskResult(true, false, 0, RESULT_UNCHANGED, "没有可导出的点位")
            if (written.count != expected) throw IOException("导出记录数不一致")
            // 先用同一解析器校验缓存文件
            val localOutcome = tmp.inputStream().buffered().use { Importers.parseStreamOutcome(it, "verify.$ext") }
            validateOutcome(localOutcome, format, expected)
            val out = context.contentResolver.openOutputStream(uri, "wt")
                ?: throw IOException("无法写入导出文件")
            out.use { os ->
                tmp.inputStream().use { input -> input.copyTo(os, 64 * 1024) }
                os.flush()
                if (os is FileOutputStream) runCatching { os.fd.sync() }
            }
            // 写入后回读校验
            val remoteOutcome = context.contentResolver.openInputStream(uri)?.buffered()?.use {
                Importers.parseStreamOutcome(it, "verify.$ext")
            } ?: throw IOException("导出后无法回读文件")
            validateOutcome(remoteOutcome, format, expected)
            val message = when (format) {
                ExportFormat.JSON -> "已导出 JSON 完整快照：$expected 条记录（SHA-256 校验通过）"
                else -> "已导出 ${ExportFormat.label(format)}：$expected 条记录（回读校验通过）"
            }
            return LocalTaskResult(true, true, expected, RESULT_SUCCESS, message)
        } catch (t: Throwable) {
            val msg = t.message ?: "未知错误"
            AppLog.w("ManualExport", "手动导出入库失败: $msg", t)
            return LocalTaskResult(false, false, 0, RESULT_FAILED, msg)
        } finally {
            runCatching { tmp.delete() }
        }
    }

    private fun validateOutcome(outcome: ParseOutcome, format: String, expected: Int) {
        when (outcome) {
            is ParseOutcome.ParseError -> throw IOException("导出回读校验失败：${outcome.reason}")
            is ParseOutcome.ValidEmpty -> throw IOException("导出回读校验失败：文件为空")
            is ParseOutcome.Success -> {
                if (outcome.file.skipped > 0) throw IOException("导出回读发现 ${outcome.file.skipped} 条异常记录")
                if (outcome.file.points.size != expected) throw IOException("导出回读记录数不一致：期望 $expected，实际 ${outcome.file.points.size}")
                if (format == ExportFormat.JSON) {
                    val meta = outcome.file.metadata
                    if (meta == null || meta.version < BackupFormat.CHECKSUM_VERSION || !meta.checksumVerified || meta.scope != BackupFormat.FULL) {
                        throw IOException("JSON 完整备份校验未通过")
                    }
                }
            }
        }
    }

    private fun ensureBackupFolder(root: SyncFolder): SyncFolder {
        root.findDirectory(BACKUP_SUBDIR_NAME)?.let { return it }
        if (root.findFile(BACKUP_SUBDIR_NAME) != null) {
            throw IOException("导出文件夹中已存在同名文件 $BACKUP_SUBDIR_NAME")
        }
        return root.createDirectory(BACKUP_SUBDIR_NAME)
            ?: throw IOException("无法创建备份文件夹 $BACKUP_SUBDIR_NAME")
    }

    private fun uniqueBackupName(dir: SyncFolder, format: String, nowMs: Long): String {
        val dt = LocalDateTime.ofInstant(Instant.ofEpochMilli(nowMs), ZoneId.systemDefault())
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS", Locale.US).format(dt)
        val prefix = if (format == ExportFormat.JSON) "TimelineVoyager-backup" else "TimelineVoyager"
        val ext = ExportFormat.extension(format)
        var name = "$prefix-$stamp.$ext"
        var index = 2
        while (dir.findFile(name)?.exists == true) {
            name = "$prefix-$stamp-$index.$ext"
            index++
        }
        return name
    }

    /** 读取 JSON 备份并生成恢复预览，不修改数据库。 */
    fun inspectBackup(context: Context, uri: Uri): BackupInspection {
        return try {
            val outcome = context.contentResolver.openInputStream(uri)?.buffered()?.use {
                Importers.parseBackupStream(it)
            } ?: return BackupInspection(false, null, "无法读取备份文件")
            when (outcome) {
                is ParseOutcome.ParseError -> BackupInspection(false, null, outcome.reason)
                is ParseOutcome.ValidEmpty -> {
                    val meta = outcome.file.metadata
                    val doc = outcome.file.backup
                    if (meta == null || doc == null) BackupInspection(false, null, "不是 TimelineVoyager JSON 备份")
                    else BackupInspection(true, BackupFormat.preview(doc.points, meta), "")
                }
                is ParseOutcome.Success -> {
                    val meta = outcome.file.metadata
                    val doc = outcome.file.backup
                    if (meta == null || doc == null) BackupInspection(false, null, "不是 TimelineVoyager JSON 备份")
                    else BackupInspection(true, BackupFormat.preview(doc.points, meta), "")
                }
            }
        } catch (t: Throwable) {
            BackupInspection(false, null, t.message ?: "读取备份失败")
        }
    }

    /**
     * 从完整 JSON 备份恢复：
     * - 旧版 v1 备份允许结构校验通过后恢复；v2 必须校验 recordCount/SHA-256；
     * - 增量备份只支持合并导入，禁止用于完整恢复；
     * - 现有数据为空或用户已明确确认空备份前，不会直接清空；替换前必须生成并校验 SQLite 备份。
     */
    fun restoreBackup(
        context: Context,
        repo: PointRepository,
        uri: Uri,
        allowEmptySnapshot: Boolean = false
    ): LocalTaskResult = DataOperationLock.withLock {
        try {
            val outcome = context.contentResolver.openInputStream(uri)?.buffered()?.use {
                Importers.parseBackupStream(it)
            } ?: throw IOException("无法读取备份文件")
            val file = when (outcome) {
                is ParseOutcome.ParseError -> throw IOException("备份校验失败：${outcome.reason}")
                is ParseOutcome.ValidEmpty -> outcome.file
                is ParseOutcome.Success -> outcome.file
            }
            val doc: BackupDocument = file.backup ?: throw IOException("不是 TimelineVoyager JSON 备份文件")
            val meta: BackupMetadata = file.metadata ?: throw IOException("备份缺少元数据")
            if (meta.scope != BackupFormat.FULL) throw IOException("增量备份仅支持合并导入，不能用于完整恢复")
            if (meta.version >= BackupFormat.CHECKSUM_VERSION && !meta.checksumVerified) throw IOException("备份 SHA-256 校验未通过")
            val existing = repo.countAll()
            if (doc.points.isEmpty() && existing > 0 && !allowEmptySnapshot) {
                return@withLock LocalTaskResult(false, false, 0, RESULT_EMPTY_SNAPSHOT, "这是合法空备份；当前有 $existing 条数据，请确认后再清空恢复")
            }
            if (existing > 0) {
                DatabaseBackup.backup(context, "pre-restore") ?: throw IOException("恢复前数据库备份失败，已取消恢复")
            }
            val applied = repo.restoreBackup(doc)
            if (repo.countAll() != applied) throw IOException("恢复后记录数校验失败，已保留原数据库")
            val s = repo.settings
            s.localImportSnapshotSha = ""
            s.localImportProcessed = "{}"
            val message = if (doc.points.isEmpty()) "已恢复空备份并清空本地数据（恢复前数据库已备份）"
            else "完整备份恢复成功：$applied 条点位，原来源/时间/类型/分段/元数据已保留（恢复前数据库已备份）"
            AppLog.i("Restore", message)
            LocalTaskResult(true, true, applied, RESULT_SUCCESS, message)
        } catch (t: Throwable) {
            AppLog.w("Restore", "备份恢复失败: ${t.message}", t)
            LocalTaskResult(false, false, 0, RESULT_FAILED, t.message ?: "恢复失败")
        }
    }

    fun displayName(context: Context, uri: Uri): String {
        return try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null
            }
        } catch (_: Throwable) {
            null
        } ?: uri.lastPathSegment?.substringAfterLast('/') ?: ""
    }
}
