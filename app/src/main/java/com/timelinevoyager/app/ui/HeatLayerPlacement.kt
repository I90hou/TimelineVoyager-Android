// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 I90hou and TimelineVoyager Android contributors
// Native Android port based on TimelineVoyager (MIT); see LICENSE and licenses/.
package com.timelinevoyager.app.ui

import com.timelinevoyager.app.diagnostics.AppLog
import org.maplibre.android.maps.Style
import org.maplibre.android.style.layers.HeatmapLayer
import org.maplibre.android.style.layers.SymbolLayer

/**
 * 热力图层插入策略：优先动态查找样式中的首个 SymbolLayer 并插入其下（避免遮住标注）；
 * 找不到 SymbolLayer 或插入失败时，退回到“插到首个应用自有图层之下”，再失败则追加到顶层。
 * 任何样式结构变化都不允许抛出异常阻断热力图创建。
 */
object HeatLayerPlacement {
    const val BELOW_FIRST_SYMBOL = "below-first-symbol"
    const val BELOW_FALLBACK_ANCHOR = "below-fallback-anchor"
    const val TOP_FALLBACK = "top-fallback"
    const val FAILED = "failed"

    fun insert(st: Style, layer: HeatmapLayer, fallbackAnchorIds: List<String>): String {
        val firstSymbol = runCatching { st.layers.firstOrNull { it is SymbolLayer } }.getOrNull()
        if (firstSymbol != null) {
            val ok = runCatching {
                st.addLayerBelow(layer, firstSymbol.id)
                st.getLayer(layer.id) != null
            }.getOrElse { t ->
                AppLog.w("HeatPlacement", "below first symbol(${firstSymbol.id}) failed: ${t.message}")
                false
            }
            if (ok) return BELOW_FIRST_SYMBOL
            if (runCatching { st.getLayer(layer.id) != null }.getOrDefault(false)) return BELOW_FIRST_SYMBOL
        }
        for (anchor in fallbackAnchorIds) {
            val exists = runCatching { st.getLayer(anchor) != null }.getOrDefault(false)
            if (!exists) continue
            val ok = runCatching {
                st.addLayerBelow(layer, anchor)
                st.getLayer(layer.id) != null
            }.getOrElse { t ->
                AppLog.w("HeatPlacement", "below fallback anchor($anchor) failed: ${t.message}")
                false
            }
            if (ok) return BELOW_FALLBACK_ANCHOR
            if (runCatching { st.getLayer(layer.id) != null }.getOrDefault(false)) return BELOW_FALLBACK_ANCHOR
        }
        val top = runCatching {
            st.addLayer(layer)
            st.getLayer(layer.id) != null
        }.getOrElse { t ->
            AppLog.e("HeatPlacement", "add photo heat layer at top failed", t)
            false
        }
        if (top) return TOP_FALLBACK
        return FAILED
    }
}