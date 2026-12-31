package com.timelinevoyager.app.ui

import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.timelinevoyager.app.MainActivity
import com.timelinevoyager.app.debugState
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ZoomCaptureTest {
    @Test
    fun captureZoomLevels() {
        val inst = InstrumentationRegistry.getInstrumentation()
        val device = UiDevice.getInstance(inst)
        val scenario = ActivityScenario.launch(MainActivity::class.java)
        try {
            var waited = 0
            while (waited < 60 && (debugState == null || debugState!!.initialLoading)) {
                SystemClock.sleep(250)
                waited++
            }
            val state = debugState
            assertNotNull("TvAppState not ready", state)
            inst.runOnMainSync {
                if (!state!!.heatOn) state.toggleHeat()
                state.sheetExpanded = false
                state.mapController.focus(29.5165, 106.4937, 13.5)
            }
            SystemClock.sleep(3000)
            val dir = File(inst.targetContext.getExternalFilesDir(null), "shots").apply {
                mkdirs()
                listFiles()?.forEach { it.delete() }
            }
            val levels = listOf(
                13.5 to "13.5_res11",
                13.0 to "13.0_res10",
                11.8 to "11.8_res9",
                10.0 to "10.0_res8",
                8.0 to "8.0_res7",
                6.6 to "6.6_res6",
                5.6 to "5.6_res5",
                4.4 to "4.4_res4",
                3.4 to "3.4_res3"
            )
            for ((zoom, label) in levels) {
                inst.runOnMainSync {
                    state!!.mapController.focus(29.5165, 106.4937, zoom)
                }
                SystemClock.sleep(2400)
                val f = File(dir, "h3_$label.png")
                device.takeScreenshot(f, 1.0f, 100)
                Log.i("TVPerf", "SHOT h3_$label zoom=$zoom")
                SystemClock.sleep(300)
            }
            assertTrue(state!!.heatOn)
        } finally {
            scenario.close()
        }
    }
}
