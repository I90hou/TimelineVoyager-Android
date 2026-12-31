// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.data

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 进程级数据操作互斥锁。
 * 手动导入/导出、文件夹定时导入、定时备份、清空、完整恢复和数据库迁移备份必须共用此锁，
 * 不依赖 UI 的 busyText，也不依赖 SQLite 写锁来保护“读快照 + 写文件 + 状态提交”的复合操作。
 */
object DataOperationLock {
    private val lock = ReentrantLock(true)

    fun <T> withLock(block: () -> T): T = lock.withLock(block)

    fun isLocked(): Boolean = lock.isLocked
}