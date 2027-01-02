// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.SettingsStore
import com.timelinevoyager.app.domain.SamplingZones
import com.timelinevoyager.app.feature.FeatureRegistry
import com.timelinevoyager.app.feature.GpsTrackerFeature
import com.timelinevoyager.app.feature.GpsTrackerHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** GPS TRACK 可插拔契约：关闭时返回 null，开启时通过接口完成配置持久化。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class GpsTrackerFeatureTest {
    private lateinit var app: Application
    private lateinit var host: GpsTrackerHost
    private var lastLocationCallback: Triple<Double, Double, Double?>? = null

    @Before fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        app.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences(LocationTrackingService.STATUS_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
        host = object : GpsTrackerHost {
            override val context: Context get() = app
            override val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            override fun showMessage(text: String, ms: Long) {}
            override fun onCurrentLocation(lat: Double, lng: Double, timeMs: Long, altitude: Double?) {
                lastLocationCallback = Triple(lat, lng, altitude)
            }
            override fun onTrackPointSaved() {}
        }
    }

    @Test fun registryReturnsNullWhenPluginDisabledAndInstanceWhenEnabled() {
        assertNull(FeatureRegistry.createGpsTracker(host, enabled = false))
        val feature = FeatureRegistry.createGpsTracker(host, enabled = true)
        assertNotNull(feature)
        assertFalse(feature!!.trackingActive)
    }

    @Test fun featureInterfacePersistsSamplingSettingsAndReportsStatus() {
        app.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("gps_high_accuracy_mode", true)
            .commit()
        val saved = SettingsStore(app)
        assertEquals("dynamic", saved.gpsSamplingMode)
        assertFalse(
            "旧版持久化的高精度开关不应被继承",
            app.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE).contains("gps_high_accuracy_mode")
        )
        val feature = FeatureRegistry.createGpsTracker(host, enabled = true)!!
        assertTrue(feature.saveDynamicSettings(SamplingZones.defaults()).isEmpty())
        assertEquals("dynamic", feature.samplingMode)
        assertFalse(feature.hikeHighAccuracyActive)
        assertFalse(feature.providerUnavailable)
    }

    @Test fun statusBroadcastCarriesCurrentAltitudeToHost() {
        val feature = FeatureRegistry.createGpsTracker(host, enabled = true)!!
        val intent = android.content.Intent(GpsTrackerFeature.STATUS_ACTION).apply {
            putExtra(LocationTrackingService.EXTRA_ACTIVE, true)
            putExtra(LocationTrackingService.EXTRA_CURRENT_LAT, 29.56301)
            putExtra(LocationTrackingService.EXTRA_CURRENT_LNG, 106.55164)
            putExtra(LocationTrackingService.EXTRA_CURRENT_ALTITUDE, 258.0)
            putExtra(LocationTrackingService.EXTRA_CURRENT_TIME, 1_700_000_000_000L)
        }
        feature.onStatusIntent(intent)
        assertEquals(Triple(29.56301, 106.55164, 258.0), lastLocationCallback)
    }
}
