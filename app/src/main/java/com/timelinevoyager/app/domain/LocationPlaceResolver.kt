// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
package com.timelinevoyager.app.domain

import android.content.Context
import android.location.Address
import android.location.Geocoder
import java.util.Locale

/** 当前定位点解析出的五级地点信息；离线数据只覆盖到县级/一级行政区，乡级由系统地理编码补齐。 */
data class LocationPlace(
    val country: String? = null,
    val province: String? = null,
    val prefecture: String? = null,
    val county: String? = null,
    val township: String? = null
)

object LocationPlaceResolver {
    private val TOWNSHIP_SUFFIX = Regex("(街道|镇|乡|苏木)$")
    private val TOWNSHIP_IN_LINE = Regex("^([\\u4e00-\\u9fa5]{1,12}?(?:街道|镇|乡|苏木))")

    /**
     * 离线行政区索引解析：中国大陆返回国家/省/地级/县级；港澳台与海外返回国家/一级行政区。
     * 离线资产不包含乡级，[LocationPlace.township] 为 null。
     */
    internal fun resolveOffline(index: ExplorationIndex?, lat: Double, lng: Double): LocationPlace {
        if (index == null || !lat.isFinite() || !lng.isFinite()) return LocationPlace()
        val county = index.china.locate(lat, lng)
        if (county != null && !isChinaGlobalHandledCounty(county.code)) {
            val provinceName = county.provinceName.ifBlank {
                index.china.province(county.provinceCode)?.name.orEmpty()
            }
            val provinceType = index.china.province(county.provinceCode)?.type.orEmpty()
            val prefectureName = county.prefectureName.ifBlank {
                if (provinceType == "直辖市") provinceName else "省直辖县级行政区"
            }
            return LocationPlace(
                country = "中国",
                province = provinceName.takeIf { it.isNotBlank() },
                prefecture = prefectureName.takeIf { it.isNotBlank() },
                county = county.name.takeIf { it.isNotBlank() },
                township = null
            )
        }
        val global = index.global?.locate(lat, lng) ?: return LocationPlace()
        return LocationPlace(
            country = global.countryNameZh.ifBlank { global.countryNameEn }.takeIf { it.isNotBlank() },
            province = global.displayName.takeIf { it.isNotBlank() },
            prefecture = null,
            county = null,
            township = null
        )
    }

    /**
     * 以离线行政区索引为主，补齐国家/省/地级/县级；乡级尝试从系统 Geocoder 的地址行中提取。
     * 系统 Geocoder 不可用或无网络时，乡级保持为空，不影响其余层级展示。
     */
    fun resolve(context: Context, index: ExplorationIndex?, lat: Double, lng: Double): LocationPlace {
        val offline = resolveOffline(index, lat, lng)
        val system = runCatching { resolveSystem(context, lat, lng, offline) }.getOrNull()
            ?: return offline
        return LocationPlace(
            country = offline.country ?: system.country,
            province = offline.province ?: system.province,
            prefecture = offline.prefecture ?: system.prefecture,
            county = offline.county ?: system.county,
            township = offline.township ?: system.township
        )
    }

    private fun resolveSystem(
        context: Context,
        lat: Double,
        lng: Double,
        offline: LocationPlace
    ): LocationPlace? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(context.applicationContext, Locale.SIMPLIFIED_CHINESE)
        @Suppress("DEPRECATION")
        val address: Address = geocoder.getFromLocation(lat, lng, 1)?.firstOrNull() ?: return null
        val line = address.getAddressLine(0).orEmpty()
        val township = extractTownship(line, offline.county) ?: address.subLocality
            ?.takeIf { it.isNotBlank() && it != offline.county && it != offline.prefecture && TOWNSHIP_SUFFIX.containsMatchIn(it) }
        return LocationPlace(
            country = address.countryName?.takeIf { it.isNotBlank() },
            province = address.adminArea?.takeIf { it.isNotBlank() },
            prefecture = (address.subAdminArea ?: address.locality)?.takeIf { it.isNotBlank() },
            county = address.subLocality?.takeIf { it.isNotBlank() && it != township },
            township = township?.takeIf { it.isNotBlank() }
        )
    }

    internal fun extractTownship(addressLine: String, county: String?): String? {
        if (addressLine.isBlank()) return null
        val tail = if (!county.isNullOrBlank() && addressLine.contains(county)) {
            addressLine.substringAfter(county).trimStart(' ', ',', '，', '·', '-')
        } else {
            addressLine
        }
        return TOWNSHIP_IN_LINE.find(tail)?.groupValues?.getOrNull(1)
    }
}
