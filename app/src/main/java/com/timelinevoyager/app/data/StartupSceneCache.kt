// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.data

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * 首屏快照缓存：上一次“全部年份”场景的轨迹/离散点 GeoJSON 与四格统计。
 * 仅用于启动时立即显示地图内容，数据库加载完成后仍由真实数据重新计算并覆盖。
 * 以 dataset_updated_at + 连线规则哈希做失效校验，不修改数据库结构、不写入任何轨迹数据。
 */
object StartupSceneCache {
    private const val VERSION = 3
    private const val MAGIC = 0x54565343 // "TVSC"
    private const val MAX_BYTES = 64 * 1024 * 1024
    private fun cacheFile(context: Context) = File(context.applicationContext.filesDir, "startup_scene_v1.bin")

    data class Snapshot(
        val totalPoints: Int,
        val totalDistanceKm: Double,
        val activeDays: Int,
        val regionCount: Int,
        val tracksJson: String,
        val dotsJson: String
    )

    fun save(context: Context, datasetUpdatedAt: Long, ruleHash: Int, snapshot: Snapshot) {
        if (datasetUpdatedAt <= 0L) return
        val target = cacheFile(context)
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            val tracks = snapshot.tracksJson.toByteArray(Charsets.UTF_8)
            val dots = snapshot.dotsJson.toByteArray(Charsets.UTF_8)
            if (tracks.size > MAX_BYTES || dots.size > MAX_BYTES) return
            DataOutputStream(BufferedOutputStream(tmp.outputStream(), 64 * 1024)).use { out ->
                out.writeInt(MAGIC)
                out.writeInt(VERSION)
                out.writeLong(datasetUpdatedAt)
                out.writeInt(ruleHash)
                out.writeInt(snapshot.totalPoints)
                out.writeDouble(snapshot.totalDistanceKm)
                out.writeInt(snapshot.activeDays)
                out.writeInt(snapshot.regionCount)
                out.writeInt(tracks.size)
                out.write(tracks)
                out.writeInt(dots.size)
                out.write(dots)
            }
            if (!tmp.renameTo(target)) {
                target.delete()
                tmp.renameTo(target)
            }
        } catch (_: Throwable) {
            tmp.delete()
        }
    }

    fun load(context: Context, datasetUpdatedAt: Long, ruleHash: Int): Snapshot? {
        if (datasetUpdatedAt <= 0L) return null
        val f = cacheFile(context)
        if (!f.isFile) return null
        return try {
            DataInputStream(BufferedInputStream(f.inputStream(), 64 * 1024)).use { inp ->
                if (inp.readInt() != MAGIC) return null
                if (inp.readInt() != VERSION) return null
                if (inp.readLong() != datasetUpdatedAt) return null
                if (inp.readInt() != ruleHash) return null
                val totalPoints = inp.readInt()
                val distance = inp.readDouble()
                val activeDays = inp.readInt()
                val regionCount = inp.readInt()
                val tracksLen = inp.readInt()
                if (tracksLen < 0 || tracksLen > MAX_BYTES) return null
                val tracks = ByteArray(tracksLen)
                inp.readFully(tracks)
                val dotsLen = inp.readInt()
                if (dotsLen < 0 || dotsLen > MAX_BYTES) return null
                val dots = ByteArray(dotsLen)
                inp.readFully(dots)
                Snapshot(
                    totalPoints = totalPoints,
                    totalDistanceKm = distance,
                    activeDays = activeDays,
                    regionCount = regionCount,
                    tracksJson = String(tracks, Charsets.UTF_8),
                    dotsJson = String(dots, Charsets.UTF_8)
                )
            }
        } catch (_: Throwable) {
            null
        }
    }
}
