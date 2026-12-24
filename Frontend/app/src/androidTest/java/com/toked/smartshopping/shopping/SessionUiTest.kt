package com.toked.smartshopping.shopping

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.toked.smartshopping.ui.theme.SmartShoppingTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.math.BigDecimal

/** SESSION-02/03 and COMPARE-01 screens with fixed state; no backend needed. */
class SessionUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun vnd(amount: String) = Money("VND", BigDecimal(amount))
    private val budget = BudgetSummary(vnd("500000"), vnd("60000"), vnd("440000"), true, emptyList(), vnd("0"), emptyList())
    private val milk = SessionItem("i1", "Sữa tươi 1L", "r1", null, Quantity.parse("1"), "hộp", "RECOMMENDED", vnd("30000"), "PENDING", "c1")
    private val session = ShoppingSession("s", 1, "plan", "ACTIVE", listOf(milk), budget, vnd("0"), true, null)
    private val refs = PlanUiState(retailers = listOf(PlanReference("r1", "Chuỗi A", "ACTIVE"), PlanReference("r2", "Chuỗi B", "ACTIVE")),
        categories = listOf(PlanReference("c1", "Sữa", "ACTIVE")))
    private fun offer(id: String, retailer: String, name: String, price: String?, unitPrice: String?, freshness: String = "FRESH") = Offer(OfferRef("CATALOG", id), "v1",
        Product("p-$id", name, "c1", "hộp", Quantity.parse("1"), null, null, null, null), null, retailer, null, "VND", price?.let(::vnd), "https://www.fixture.example.test/a",
        "2026-12-22T01:00:00Z", "RETAILER", freshness, "IN_STOCK", null, null, null, unitPrice?.let(::vnd), emptyList())
    private val picker = CatalogUiState(status = "READY", plan = ShoppingPlanView(ShoppingPlan("plan", 3, 1, PlanState.IN_PROGRESS, vnd("500000"),
        listOf(Selection("r1", null), Selection("r2", null)), listOf("c1"), 3, budget, "READY", "2026-12-22T00:00:00Z", "2026-12-22T00:00:00Z"), emptyList(), 1, null, emptyList()))

    @Test fun crossAsksToRemoveOrReplaceAndAddOpensThePicker() {
        val actions = mutableListOf<SessionAction>()
        compose.setContent { SmartShoppingTheme { SessionContent(SessionUiState(open = true, session = session, askRemove = milk), refs, { actions += it }) } }
        compose.onNodeWithText("Tìm sản phẩm thay thế").performClick(); assertEquals(SessionAction.StartChange("i1"), actions.last())
        compose.onNodeWithText("Bỏ sản phẩm").performClick(); assertEquals(SessionAction.Outcome("i1", "REMOVED_BY_USER"), actions.last())
        compose.onNodeWithText("Đóng").performClick(); assertEquals(SessionAction.CancelRemove, actions.last())
        compose.onNodeWithContentDescription("Bỏ hoặc thay Sữa tươi 1L").assertExists()
        compose.onNodeWithText("+ Thêm món").assertExists()
    }
    @Test fun historyShowsTheOldItemWithItsReplacement() {
        val history = ShoppingHistory("h", "plan", listOf(milk.copy(status = "REPLACED"), milk.copy(id = "i2", name = "Sữa hạt 1L", status = "PURCHASED", origin = "REPLACEMENT", replacesId = "i1")), vnd("30000"), true, "2026-12-23T01:00:00Z")
        compose.setContent { SmartShoppingTheme { SessionContent(SessionUiState(open = true, history = history), refs, {}) } }
        compose.onNodeWithText("Thay bằng Sữa hạt 1L ×1").assertIsDisplayed(); compose.onNodeWithText("Thay cho Sữa tươi 1L ×1").assertIsDisplayed(); compose.onNodeWithText("Đã thay thế").assertIsDisplayed()
    }
    @Test fun comparingWhilePickingShowsUnitPricesAndConfirmation() {
        val small = offer("o1", "r1", "Sữa tươi 1L", "30000", "30000"); val big = offer("o2", "r2", "Sữa tươi 900ml", "29000", "32222", "EXPIRED")
        val actions = mutableListOf<CatalogAction>()
        compose.setContent { SmartShoppingTheme { SessionContent(SessionUiState(open = true, session = session, change = ItemChange(milk)), refs, {},
            picker = picker.copy(compare = true, groups = listOf(ComparisonGroup("Sữa tươi 1L", listOf(small, big), true, "l", "o1"))), onPickerAction = { actions += it }) } }
        compose.onNodeWithText("Thay Sữa tươi 1L").assertIsDisplayed()
        compose.onNodeWithText("Ngân sách kế hoạch").assertDoesNotExist()
        val list = compose.onNodeWithTag("catalog-list")
        list.performScrollToNode(hasText("Tương đương, cần xác nhận")); compose.onNodeWithText("Chuỗi A · Rẻ nhất").assertExists()
        compose.onNodeWithText("30.000 ₫/lít", substring = true).assertExists()
        compose.onNodeWithContentDescription("Thêm Sữa tươi 1L vào giỏ hàng").performClick(); assertEquals(CatalogAction.Add(small), actions.last())
        compose.onNodeWithText("Theo nơi mua").performClick(); assertEquals(CatalogAction.Compare(false), actions.last())
    }
    @Test fun aNewRouteIsShownWithItsCostBeforeItIsAccepted() {
        val stop = RouteStop("1", 1, "r2", "Chuỗi B Quận 1", null, GeoPoint(10.0, 106.0), "GEOAPIFY", 1000.0, 200.0)
        val route = ShoppingRoute("rp", "READY", listOf(stop), emptyList(), 1000.0, 200.0, emptyList(), emptyList(), listOf("© OpenStreetMap"))
        val change = ItemChange(milk, offer("o2", "r2", "Sữa tươi 900ml", "29000", null), proposal = ItemProposal("p", 1, true, listOf(ShoppingWarning("OVER_BUDGET", "", emptyList()))),
            route = RouteProposal("rp", route, 1200.0, 300.0, null))
        val actions = mutableListOf<SessionAction>()
        compose.setContent { SmartShoppingTheme { SessionContent(SessionUiState(open = true, session = session, change = change), refs, { actions += it }, picker = picker) } }
        compose.onNodeWithText("Xa hơn 1,2 km · lâu hơn 5 phút").assertIsDisplayed()
        compose.onNodeWithText("1. Chuỗi B Quận 1").assertIsDisplayed(); compose.onNodeWithText("vượt ngân sách", substring = true).assertExists()
        compose.onNodeWithText("Đổi món và tuyến").performClick(); assertEquals(SessionAction.AcceptRoute, actions.last())
        compose.onNodeWithText("Giữ tuyến cũ").performClick(); assertEquals(SessionAction.CancelChange, actions.last())
    }
}
