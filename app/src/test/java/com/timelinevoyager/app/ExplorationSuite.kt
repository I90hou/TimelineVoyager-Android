package com.timelinevoyager.app.domain

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.timelinevoyager.app.data.KIND_TRACK
import com.timelinevoyager.app.data.TrackPoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExplorationSuite {

    private fun pt(lat: Double, lng: Double, t: Long = 1_700_000_000_000L, seg: String = "s") =
        TrackPoint(lat, lng, t, kind = KIND_TRACK, segment = seg)

    @Test
    fun globalExplorationHierarchyRulesAndStates() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val t0 = System.nanoTime()
        val index = ExplorationIndex.load(context)
        val loadMs = (System.nanoTime() - t0) / 1_000_000.0
        val global = index.global
        assertNotNull("全球一级行政区资产应可用", global)
        assertEquals(4253, global!!.totalUnits)
        assertEquals(250, global.countries.size)

        // 配置粒度（分母）与数据覆盖
        val counts = global.countries.associate { it.code to it.totalUnits }
        assertEquals(18, counts["HKG"])
        assertEquals(21, counts["TWN"])
        assertEquals(1, counts["MAC"]) // Natural Earth 仅有 1 个可靠单元，记录为已知覆盖局限
        assertEquals(51, counts["USA"])
        assertEquals(47, counts["JPN"])
        assertEquals(16, counts["DEU"])
        assertEquals(18, counts["FRA"]) // 法国按大区
        assertEquals(11, counts["AUS"])
        assertEquals(13, counts["CAN"])
        assertEquals(4, counts["GBR"]) // 英国按 4 个构成国
        assertEquals(null, counts["CHN"]) // 中国大陆由 CTAmap 层级覆盖

        // 中国默认探索单元：333 个地级 + 117 个省直辖/直辖市区县 = 450，不把香港/澳门/台湾占位县计入
        assertEquals(333 + 117, index.totalEligibleChinaUnits())

        // 普通省份：杭州点落在地级市（杭州市）内部，只算部分探索，不把整个地级市/浙江省标成完全探索
        val zhejiangPoint = pt(30.2590, 120.1300, 1_700_000_000_000L, "z")
        val s1 = index.summarize(listOf(zhejiangPoint))
        val hangzhou = s1.units["330100"]
        assertNotNull(hangzhou)
        assertEquals("浙江省", hangzhou!!.parentName)
        assertEquals(ExplorationState.PARTIALLY_EXPLORED, hangzhou.state)
        assertTrue(hangzhou.directVisited)
        assertEquals(1, hangzhou.visitedChildren)
        assertTrue(hangzhou.totalChildren > 1)
        assertEquals(ExplorationState.PARTIALLY_EXPLORED, hangzhou.state)
        val zj = s1.chinaProvinceStats.first { it.code == "330000" }
        assertEquals(1, zj.exploredUnits)
        assertEquals(1, zj.partialUnits)
        assertEquals(0, zj.fullUnits)
        assertTrue(zj.totalUnits > 1)
        assertEquals(1, s1.chinaExploredUnits)
        assertEquals(1, s1.chinaPartialUnits)
        assertEquals(0, s1.chinaFullUnits)
        val cn = s1.countryStats.first { it.code == "CN" }
        assertEquals(450, cn.totalUnits)
        assertEquals(1, cn.exploredUnits)
        assertEquals(ExplorationState.PARTIALLY_EXPLORED, cn.state)
        assertEquals(100.0 / 450.0, cn.percent, 1e-9)

        // 直辖市区县：重庆九龙坡区是叶级探索单元，到访即完全探索该区县，但重庆市整体仍为 1/38 部分探索
        val cqPoint = pt(29.5165, 106.4937, 1_700_100_000_000L, "cq")
        val s2 = index.summarize(listOf(cqPoint))
        val jiulongpo = s2.units["500107"]
        assertNotNull(jiulongpo)
        assertEquals(ExplorationState.FULLY_EXPLORED, jiulongpo!!.state)
        assertEquals("区县", jiulongpo.levelLabel)
        assertEquals("重庆市", jiulongpo.parentName)
        val cqProv = s2.chinaProvinceStats.first { it.code == "500000" }
        assertEquals(1, cqProv.exploredUnits)
        assertEquals(0, cqProv.partialUnits)
        assertEquals(1, cqProv.fullUnits)
        assertTrue("重庆应按区县为探索单元", cqProv.totalUnits >= 37)
        val cqCountry = s2.countryStats.first { it.code == "CN" }
        assertEquals(ExplorationState.PARTIALLY_EXPLORED, cqCountry.state)

        // 国际：默认一级行政区，访问一个州/县/大区只让该单元完全探索，国家保持部分探索
        val international = listOf(
            pt(35.6762, 139.6503, 1_700_200_000_000L, "jp1"),   // Tokyo, Japan
            pt(34.6937, 135.5023, 1_700_200_100_000L, "jp2"),   // Osaka, Japan
            pt(40.7128, -74.0060, 1_700_200_200_000L, "us1"),   // New York, USA
            pt(48.8566, 2.3522, 1_700_200_300_000L, "fr1"),     // Paris, France
            pt(52.5200, 13.4050, 1_700_200_400_000L, "de1"),    // Berlin, Germany
            pt(-33.8688, 151.2093, 1_700_200_500_000L, "au1"),  // Sydney, Australia
            pt(43.6532, -79.3832, 1_700_200_600_000L, "ca1"),   // Toronto, Canada
            pt(51.5074, -0.1278, 1_700_200_700_000L, "gb1"),    // London, UK
            pt(22.3193, 114.1694, 1_700_200_800_000L, "hk1"),   // Hong Kong
            pt(25.0330, 121.5654, 1_700_200_900_000L, "tw1"),   // Taipei, Taiwan
            pt(22.1987, 113.5439, 1_700_201_000_000L, "mo1")    // Macao
        )
        val s3 = index.summarize(international)
        val byCode = s3.countryStats.associateBy { it.code }
        assertEquals(2, byCode["JPN"]!!.exploredUnits)
        assertEquals(ExplorationState.PARTIALLY_EXPLORED, byCode["JPN"]!!.state)
        assertEquals(1, byCode["USA"]!!.exploredUnits)
        assertEquals(ExplorationState.PARTIALLY_EXPLORED, byCode["USA"]!!.state)
        assertEquals(1, byCode["FRA"]!!.exploredUnits)
        assertEquals(1, byCode["DEU"]!!.exploredUnits)
        assertEquals(1, byCode["AUS"]!!.exploredUnits)
        assertEquals(1, byCode["CAN"]!!.exploredUnits)
        assertEquals(1, byCode["GBR"]!!.exploredUnits)
        assertEquals(1, byCode["HKG"]!!.exploredUnits)
        assertEquals(18, byCode["HKG"]!!.totalUnits)
        assertEquals(1, byCode["TWN"]!!.exploredUnits)
        assertEquals(21, byCode["TWN"]!!.totalUnits)
        assertEquals(1, byCode["MAC"]!!.exploredUnits)
        assertEquals(1, byCode["MAC"]!!.totalUnits)
        assertEquals(ExplorationState.FULLY_EXPLORED, byCode["MAC"]!!.state)
        assertEquals("中国香港", byCode["HKG"]!!.nameZh)
        assertEquals("中国台湾", byCode["TWN"]!!.nameZh)
        assertEquals("中国澳门", byCode["MAC"]!!.nameZh)
        // 每个到访的国际一级单元都是叶级完全探索；国家父级为部分探索
        assertEquals(11, s3.globalUnits.size)
        assertTrue(s3.globalUnits.values.all { it.state == ExplorationState.FULLY_EXPLORED })
        assertTrue(s3.units.isEmpty()) // 国际点不被 CTAmap 中国层级重复计入

        // 港澳台不再落入旧 CTAmap 占位县
        assertNull(index.resolveDisplayCode("810000"))
        assertNull(index.resolveDisplayCode("710000"))
        assertNull(index.resolveDisplayCode("820000"))
        assertTrue(index.resolveDisplayCode("330100") == "330100")
        assertTrue(index.resolveDisplayCode("330106") == "330100")
        assertEquals("500107", index.resolveDisplayCode("500107"))

        // 选区状态与父子聚合分离：父级部分探索不静默变成完全探索
        val sel = index.buildSelection("330100", s1)
        assertNotNull(sel)
        assertEquals(ExplorationState.PARTIALLY_EXPLORED, sel!!.state)
        assertEquals(1, sel.visitedChildren)
        assertTrue(sel.totalChildren > 1)
        val zjSel = index.buildSelection("330000", s1)
        assertNull(zjSel) // 普通省不是探索单元，点击/选择应落到地级市
        val leafSel = index.buildSelection("500107", s2)
        assertEquals(ExplorationState.FULLY_EXPLORED, leafSel!!.state)
        val hkUnit = s3.globalUnits.keys.first { it.startsWith("G:HKG:") }
        assertEquals(ExplorationState.FULLY_EXPLORED, index.buildSelection(hkUnit, s3)!!.state)

        // 渲染：中国探索要素 450 + 全球相关一级单元；国家/地级聚合状态随属性 st 输出
        val json = index.renderGeoJson(AdminDetailLevel.OVERVIEW, s2, null)
        val features = org.json.JSONObject(json).getJSONArray("features")
        assertEquals(450 + 4253, features.length())
        var found500107 = false
        var foundUsa = false
        for (i in 0 until features.length()) {
            val props = features.getJSONObject(i).getJSONObject("properties")
            val c = props.getString("c")
            if (c == "500107") {
                found500107 = true
                assertEquals(ExplorationState.FULLY_EXPLORED.ordinal, props.getInt("st"))
                assertEquals(1, props.getInt("cnt"))
            }
            if (c.startsWith("G:USA:")) {
                foundUsa = true
                assertEquals(ExplorationState.NOT_EXPLORED.ordinal, props.getInt("st"))
            }
        }
        assertTrue(found500107)
        assertTrue(foundUsa)
        // 视口过滤在高缩放只生成局部要素
        val local = index.renderGeoJson(
            AdminDetailLevel.HIGH,
            s2,
            GeoBounds(29.40, 29.65, 106.35, 106.65)
        )
        val localCount = org.json.JSONObject(local).getJSONArray("features").length()
        assertTrue("高缩放重庆局部视口要素应远小于全国/全球全量，实际=$localCount", localCount in 1..80)
        val globalLocal = index.renderGeoJson(
            AdminDetailLevel.MEDIUM,
            s3,
            GeoBounds(35.0, 36.2, 139.0, 140.2)
        )
        val glCount = org.json.JSONObject(globalLocal).getJSONArray("features").length()
        assertTrue("高缩放东京局部视口应只包含附近日本单元，实际=$glCount", glCount in 1..20)

        // 选区 GeoJSON：中国地级市与全球一级单元都可流式读取
        val selJson = index.selectionGeoJson("330100", AdminDetailLevel.MEDIUM)
        assertNotNull(selJson)
        assertTrue(selJson!!.contains("杭州市"))
        val gSel = index.selectionGeoJson(hkUnit, AdminDetailLevel.MEDIUM)
        assertNotNull(gSel)
        assertTrue(gSel!!.contains("G:HKG:"))
        // 旧数据不参与本索引；本测试只验证模型与渲染，不修改数据库
        println(String.format(Locale.US, "ExplorationSuite loadMs=%.1f overviewFeatures=%d", loadMs, features.length()))
    }
}
