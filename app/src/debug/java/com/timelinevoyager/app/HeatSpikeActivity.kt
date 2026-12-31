// SPDX-License-Identifier: GPL-3.0-only
// Spike-only activity: only present in debug builds for HeatLayerSpikeTest.
package com.timelinevoyager.app

import android.os.Bundle
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import org.maplibre.android.MapLibre
import org.maplibre.android.maps.MapLibreMap
import org.maplibre.android.maps.MapView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class HeatSpikeActivity : ComponentActivity() {
    companion object {
        @Volatile var map: MapLibreMap? = null
        @Volatile var mapViewRef: MapView? = null
        @Volatile var mapReadyLatch: CountDownLatch = CountDownLatch(1)
    }

    private var mapView: MapView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mapReadyLatch = CountDownLatch(1)
        map = null
        MapLibre.getInstance(applicationContext)
        val mv = MapView(this)
        mv.onCreate(null)
        mapView = mv
        mapViewRef = mv
        val root = FrameLayout(this).apply {
            addView(mv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        setContentView(root)
        mv.getMapAsync { m ->
            map = m
            m.uiSettings.setAttributionEnabled(false)
            m.uiSettings.setLogoEnabled(false)
            m.uiSettings.setCompassEnabled(false)
            m.setMinZoomPreference(1.0)
            m.setMaxZoomPreference(18.0)
            mapReadyLatch.countDown()
        }
    }

    fun awaitMap(): MapLibreMap? {
        mapReadyLatch.await(30, TimeUnit.SECONDS)
        return map
    }

    override fun onStart() {
        super.onStart()
        mapView?.onStart()
    }

    override fun onResume() {
        super.onResume()
        mapView?.onResume()
    }

    override fun onPause() {
        mapView?.onPause()
        super.onPause()
    }

    override fun onStop() {
        mapView?.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        mapView?.onDestroy()
        super.onDestroy()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        mapView?.onLowMemory()
    }
}