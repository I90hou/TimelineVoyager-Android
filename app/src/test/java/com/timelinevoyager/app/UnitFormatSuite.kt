// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.SettingsStore
import com.timelinevoyager.app.i18n.TvStrings
import com.timelinevoyager.app.ui.UNIT_SYSTEM_IMPERIAL
import com.timelinevoyager.app.ui.UNIT_SYSTEM_METRIC
import com.timelinevoyager.app.ui.distanceUnitLabel
import com.timelinevoyager.app.ui.formatDistance
import com.timelinevoyager.app.ui.formatLength
import com.timelinevoyager.app.ui.formatSpeed
import com.timelinevoyager.app.ui.lengthUnitLabel
import com.timelinevoyager.app.ui.speedUnitLabel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class UnitFormatSuite {
    @Test fun metricIsDefaultAndConversionsApplyForImperial() {
        assertEquals("10.0", formatDistance(10.0, UNIT_SYSTEM_METRIC))
        assertEquals("km", distanceUnitLabel(UNIT_SYSTEM_METRIC))
        assertEquals("25.0", formatSpeed(25.0, UNIT_SYSTEM_METRIC))
        assertEquals("km/h", speedUnitLabel(UNIT_SYSTEM_METRIC))
        assertEquals("500", formatLength(500.0, UNIT_SYSTEM_METRIC))
        assertEquals("m", lengthUnitLabel(UNIT_SYSTEM_METRIC))

        // 16.09344 km = 10 mi；100 km/h = 62.1 mph；500 m ≈ 1640 ft
        assertEquals("10.0", formatDistance(16.09344, UNIT_SYSTEM_IMPERIAL))
        assertEquals("mi", distanceUnitLabel(UNIT_SYSTEM_IMPERIAL))
        assertEquals("62.1", formatSpeed(100.0, UNIT_SYSTEM_IMPERIAL))
        assertEquals("mph", speedUnitLabel(UNIT_SYSTEM_IMPERIAL))
        assertEquals("1640", formatLength(500.0, UNIT_SYSTEM_IMPERIAL))
        assertEquals("ft", lengthUnitLabel(UNIT_SYSTEM_IMPERIAL))
        // ≥100 取整规则在英制下同样适用
        assertEquals("124", formatDistance(200.0, UNIT_SYSTEM_IMPERIAL))
    }

    @Test fun unitSystemPreferencePersistsAndDefaultsToMetric() {
        val context: Context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("tv_native_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        val settings = SettingsStore(context)
        assertEquals(UNIT_SYSTEM_METRIC, settings.unitSystem)
        settings.unitSystem = UNIT_SYSTEM_IMPERIAL
        assertEquals(UNIT_SYSTEM_IMPERIAL, SettingsStore(context).unitSystem)
        settings.unitSystem = "invalid"
        assertEquals(UNIT_SYSTEM_METRIC, SettingsStore(context).unitSystem)
    }

    @Test fun unitLabelsTranslateInEnglish() {
        assertEquals("Language & units", TvStrings.translateEnglish("语言与单位"))
        assertEquals("Units", TvStrings.translateEnglish("单位"))
        assertEquals("Metric (km, m)", TvStrings.translateEnglish("公制（km、m）"))
        assertEquals("Imperial (mi, ft)", TvStrings.translateEnglish("英制（mi、ft）"))
        assertEquals("Avg mph", TvStrings.translateEnglish("平均 mph"))
        assertEquals("Max mph", TvStrings.translateEnglish("最高 mph"))
        assertEquals("Radius 1640 ft", TvStrings.translateEnglish("半径 1640 ft"))
        assertEquals("Frequent places · 1640 ft clusters", TvStrings.translateEnglish("常去地点 · 1640 ft 聚类"))
    }
}
