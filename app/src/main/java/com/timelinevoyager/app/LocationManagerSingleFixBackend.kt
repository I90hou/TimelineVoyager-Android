// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import com.timelinevoyager.app.domain.DelayScheduler
import com.timelinevoyager.app.domain.SingleFixBackend
import com.timelinevoyager.app.domain.SingleFixCancelHandle
import java.util.concurrent.Executor

/** 基于 LocationManager 的单次定位后端：保存并取消 CancellationSignal / legacy listener。 */
class AndroidSingleFixBackend(
    private val locationManager: LocationManager,
    private val mainExecutor: Executor,
    private val callbackLooper: Looper = Looper.getMainLooper()
) : SingleFixBackend<Location> {
    override fun request(provider: String, callback: (Location?) -> Unit): SingleFixCancelHandle {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val signal = CancellationSignal()
            locationManager.getCurrentLocation(provider, signal, mainExecutor) { location ->
                callback(location)
            }
            return SingleFixCancelHandle { signal.cancel() }
        }
        val listener = LocationListener { location -> callback(location) }
        @Suppress("DEPRECATION")
        locationManager.requestSingleUpdate(provider, listener, callbackLooper)
        return SingleFixCancelHandle { runCatching { locationManager.removeUpdates(listener) } }
    }
}

/** 使用主线程 Handler 调度单次定位超时。 */
class HandlerDelayScheduler(private val handler: Handler) : DelayScheduler {
    override fun postDelayed(delayMs: Long, task: () -> Unit): SingleFixCancelHandle {
        val runnable = Runnable { task() }
        handler.postDelayed(runnable, delayMs)
        return SingleFixCancelHandle { handler.removeCallbacks(runnable) }
    }
}
