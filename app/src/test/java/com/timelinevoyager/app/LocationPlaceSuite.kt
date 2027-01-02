// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.domain.ExplorationIndex
import com.timelinevoyager.app.domain.LocationPlaceResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocationPlaceSuite {
    @Test fun chongqingYuzhongResolvesFourOfflineLevels() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val index = ExplorationIndex.load(context)
        val place = LocationPlaceResolver.resolveOffline(index, 29.56301, 106.55164)
        assertEquals("中国", place.country)
        assertEquals("重庆市", place.province)
        assertEquals("重庆市", place.prefecture)
        assertEquals("渝中区", place.county)
        assertNull(place.township)
    }

    @Test fun extractTownshipFromSystemAddressLine() {
        assertEquals("解放碑街道", LocationPlaceResolver.extractTownship("重庆市渝中区解放碑街道民族路158号", "渝中区"))
        assertEquals("蔡家岗镇", LocationPlaceResolver.extractTownship("重庆市北碚区蔡家岗镇嘉瑞大道", "北碚区"))
        assertNull(LocationPlaceResolver.extractTownship("重庆市渝中区民族路158号", "渝中区"))
    }
}
