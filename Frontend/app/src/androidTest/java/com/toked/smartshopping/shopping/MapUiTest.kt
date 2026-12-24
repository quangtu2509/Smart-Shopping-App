package com.toked.smartshopping.shopping

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** MAP-02 with fixed state; the tiles may or may not load. */
class MapUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val branch = PlanStore("s1", "r1", "WinMart+ Nguyễn Văn Cừ", "12 Nguyễn Văn Cừ, Quận 5", false, GeoPoint(10.77, 106.7))

    @Test fun largestTextInTheDarkThemeKeepsTheMapAndEveryActionReachable() {
        val state = MapUiState(retailers = listOf(PlanReference("r1", "WinMart", "ACTIVE"), PlanReference("r2", "Bách Hóa Xanh", "ACTIVE")), picked = listOf("r1", "r2"), start = GeoPoint(10.776, 106.7),
            nearest = listOf(NearestStore("r1", branch, 900.0, 180.0, "ROUTED"), NearestStore("r2", null, null, null, "UNAVAILABLE")), selected = "s1", opened = true)
        // What Home leaves between its top bar and tabs on a 640 dp phone.
        compose.setContent { LargeDark(480) { MapContent(state, {}) } }
        compose.assertNoCutText("large-map")
        val map = compose.onNodeWithContentDescription("Bản đồ cửa hàng.", substring = true).getUnclippedBoundsInRoot()
        assertTrue("the map keeps ${map.bottom - map.top}", map.bottom - map.top >= 120.dp)
        listOf("Xem sản phẩm", "Dẫn đường tới đây", "Không tìm thấy chi nhánh trong 25 km.", "Vị trí hiện tại", "+ Thêm cửa hàng của bạn tại đây").forEach {
            compose.onNodeWithText(it).performScrollTo().assertIsDisplayed() }
        compose.assertNoCutText("large-map-actions")
    }
}
