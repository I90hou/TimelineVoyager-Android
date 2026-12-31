// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

import android.location.Location
import com.timelinevoyager.app.data.GeofenceZone

/** In-memory edge confirmation state for app-side tracking pause zones. */
data class GeofencePauseState(
    val pausedZoneId: String? = null,
    val pendingZoneId: String? = null,
    val pendingZoneFixes: Int = 0,
    val outsideZoneFixes: Int = 0
)

data class GeofencePauseResult(
    val state: GeofencePauseState,
    val shouldPause: Boolean,
    val didEnter: GeofenceZone? = null,
    val didResume: Boolean = false,
    val departedName: String? = null
)

object GeofencePausePolicy {
    fun update(
        previous: GeofencePauseState,
        zones: List<GeofenceZone>,
        latitude: Double,
        longitude: Double,
        accuracyMeters: Float?
    ): GeofencePauseResult {
        fun distance(zone: GeofenceZone): Float {
            val result = FloatArray(1)
            Location.distanceBetween(latitude, longitude, zone.lat, zone.lng, result)
            return result[0]
        }
        var state = previous
        var resumed = false
        var departedName: String? = null
        val active = previous.pausedZoneId?.let { id -> zones.firstOrNull { it.id == id && it.enabled && it.pauseRecording } }
        if (previous.pausedZoneId != null && active == null) {
            state = state.copy(pausedZoneId = null, outsideZoneFixes = 0)
            resumed = true
        }
        if (active != null) {
            val margin = maxOf(15f, accuracyMeters ?: 0f)
            if (distance(active) <= active.radiusMeters + margin) {
                return GeofencePauseResult(state.copy(outsideZoneFixes = 0), shouldPause = true)
            }
            val outside = state.outsideZoneFixes + 1
            if (outside < 2) return GeofencePauseResult(state.copy(outsideZoneFixes = outside), shouldPause = true)
            state = state.copy(pausedZoneId = null, outsideZoneFixes = 0)
            resumed = true
            departedName = active.name
        }
        val zone = zones.firstOrNull { it.enabled && it.pauseRecording && distance(it) <= it.radiusMeters }
        if (zone == null) return GeofencePauseResult(state.copy(pendingZoneId = null, pendingZoneFixes = 0), shouldPause = false,
            didResume = resumed, departedName = departedName)
        val count = if (state.pendingZoneId == zone.id) state.pendingZoneFixes + 1 else 1
        if (count < 2) return GeofencePauseResult(state.copy(pendingZoneId = zone.id, pendingZoneFixes = count), shouldPause = false,
            didResume = resumed, departedName = departedName)
        return GeofencePauseResult(
            state.copy(pausedZoneId = zone.id, pendingZoneId = null, pendingZoneFixes = 0, outsideZoneFixes = 0),
            shouldPause = true,
            didEnter = zone,
            didResume = resumed,
            departedName = departedName
        )
    }
}
