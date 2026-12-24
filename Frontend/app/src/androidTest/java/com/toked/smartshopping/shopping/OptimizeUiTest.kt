package com.toked.smartshopping.shopping

import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.toked.smartshopping.ui.theme.SmartShoppingTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.math.BigDecimal

/** COMPARE-02, OPTIMIZE-01/02 and SUGGEST-01 screens with fixed state; no backend needed. */
class OptimizeUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private fun money(v: String) = Money("VND", BigDecimal(v))
    private fun offer(name: String, place: String, price: String) = Offer(OfferRef("CATALOG", "$name@$place"), "v1", Product("$name@$place", name, "c1", "gói", Quantity.parse("1"), null, null, null, null), null, place, null, "VND",
        money(price), "T", "2026-12-23T00:00:00Z", "RETAILER", "FRESH", "UNKNOWN", null, null, null, null, emptyList())
    private fun item(id: String, name: String, priority: String, price: String) = offer(name, "r1", price).let { ShoppingItem(id, it.product!!.id, null, it.ref, Quantity.parse("1"), "gói", priority, it, it.price) }
    private val view = BudgetSummary(money("250000"), money("260000"), money("-10000"), true, emptyList(), money("10000"), emptyList()).let { summary ->
        ShoppingPlanView(ShoppingPlan("plan", 4, 0, PlanState.BUILDING_LIST, summary.budget, listOf(Selection("r1", null), Selection("r2", null)), listOf("c1"), 3, summary, "READY", "2026-12-23T00:00:00Z", "2026-12-23T00:00:00Z"),
            listOf(item("i1", "Gạo ST25", "ESSENTIAL", "200000"), item("i2", "Bánh quy", "OPTIONAL", "60000")), null, null, emptyList()) }
    private val refs = PlanUiState(retailers = listOf(PlanReference("r1", "Bách Hóa Xanh", "ACTIVE"), PlanReference("r2", "WinMart", "ACTIVE")))
    private val move = OptimizationAction("a2", "REALLOCATE_STORE", "i1", null, "Nơi này bán rẻ hơn", true)
    private val option = OptimizationOption("o1", 1, listOf(OptimizationAction("a1", "REMOVE_ITEM", "i2", null, "Món tùy chọn", false), move), mapOf("i1" to offer("Gạo ST25", "r2", "150000")),
        BudgetSummary(money("250000"), money("150000"), money("100000"), true, emptyList(), money("0"), emptyList()), BigDecimal("110000"), 1, 2500.0, 600.0, listOf("Giá có thể khác."))

    @Test fun incompleteBasketIsShownAsPartialAndNeverCheapest() {
        val actions = mutableListOf<OptimizeAction>()
        val baskets = BasketComparison(listOf(Basket(Selection("r1", null), BigDecimal("260000"), BigDecimal("260000"), 2, 2, emptyList()), Basket(Selection("r2", null), BigDecimal("150000"), null, 1, 2, listOf("i2"))), emptyList())
        compose.setContent { SmartShoppingTheme { OptimizeContent(OptimizeUiState(OptimizeScreen.BASKETS, view, baskets), refs, { actions += it }) } }
        compose.onNodeWithText("260.000 ₫").assertIsDisplayed(); compose.onNodeWithText("Tạm tính 150.000 ₫").assertIsDisplayed(); compose.onNodeWithText("1/2 món có giá").assertIsDisplayed()
        compose.onNodeWithText("Thiếu: Bánh quy", substring = true).assertIsDisplayed(); compose.onNodeWithText("Rẻ nhất").assertDoesNotExist()
        compose.onNodeWithText("Tìm cách mua tốt hơn").performClick(); assertEquals(OptimizeAction.Optimize, actions.single())
    }
    @Test fun largestTextInTheDarkThemeKeepsEveryActionReachable() {
        val baskets = BasketComparison(listOf(Basket(Selection("r1", null), BigDecimal("1260000"), BigDecimal("1260000"), 2, 2, emptyList()), Basket(Selection("r2", null), BigDecimal("1150000"), BigDecimal("1150000"), 2, 2, emptyList())), emptyList())
        val run = SuggestionRun("r", listOf(Suggestion("s1", offer("Sữa tươi", "r2", "30000"), Quantity.parse("2"), "ESSENTIAL", "Đã mua 3 lần", BigDecimal("60000"), emptyList())), emptyList())
        var state by mutableStateOf(OptimizeUiState(OptimizeScreen.BASKETS, view, baskets))
        compose.setContent { LargeDark { OptimizeContent(state, refs, {}) } }
        val list = compose.onNodeWithTag("optimize-content")
        fun reach(name: String, vararg texts: String) = texts.forEachIndexed { i, text -> list.performScrollToNode(hasText(text, substring = true)); compose.onNodeWithText(text, substring = true).assertIsDisplayed(); compose.assertNoCutText("$name-$i") }
        reach("large-baskets", "Rẻ nhất", "Đắt hơn"); compose.onNodeWithText("Tìm cách mua tốt hơn").assertIsDisplayed()
        compose.runOnIdle { state = OptimizeUiState(OptimizeScreen.OPTIONS, view, run = OptimizationRun("r", listOf(option), emptyList()), optionId = "o1", chosen = setOf("a1", "a2")) }
        reach("large-options", "Cân bằng", "Mua Gạo ST25 tại WinMart", "Giá có thể khác."); compose.onNodeWithText("Áp dụng 2 thay đổi").assertIsDisplayed()
        compose.runOnIdle { state = state.copy(confirm = true) }; compose.onNodeWithText("Đồng ý đổi").assertIsDisplayed(); compose.assertNoCutText("large-essential-dialog")
        compose.runOnIdle { state = OptimizeUiState(OptimizeScreen.SUGGEST, view, suggestions = run, chosen = setOf("s1")) }
        reach("large-suggestions", "Đã mua 3 lần"); compose.onNodeWithText("Thêm 1 món · 60.000 ₫").assertIsDisplayed()
    }
    @Test fun suggestionsSayWhyAndWarnBeforeGoingOverBudget() {
        val actions = mutableListOf<OptimizeAction>()
        val run = SuggestionRun("r", listOf(Suggestion("s1", offer("Sữa tươi", "r2", "30000"), Quantity.parse("2"), "ESSENTIAL", "Đã mua 3 lần", BigDecimal("60000"), emptyList())), emptyList())
        var state by mutableStateOf(OptimizeUiState(OptimizeScreen.SUGGEST, view, suggestions = run))
        compose.setContent { SmartShoppingTheme { OptimizeContent(state, refs, { actions += it }) } }
        compose.onNodeWithText("Chọn món muốn thêm").assertIsNotEnabled(); compose.onNodeWithText("Đã mua 3 lần").assertIsDisplayed(); compose.onNodeWithText("WinMart · Thiết yếu").assertIsDisplayed()
        compose.onNodeWithText("2 gói · 60.000 ₫").performClick(); assertEquals(OptimizeAction.Toggle("s1"), actions.last())
        compose.runOnIdle { state = state.copy(chosen = setOf("s1")) }
        compose.onNodeWithText("Thêm các món này sẽ vượt ngân sách 70.000 ₫").assertIsDisplayed()
        compose.onNodeWithText("Thêm 1 món · 60.000 ₫").performClick(); assertEquals(OptimizeAction.Accept, actions.last())
    }
    @Test fun optionShowsEachChangeAndEssentialNeedsConfirmation() {
        val actions = mutableListOf<OptimizeAction>()
        var state by mutableStateOf(OptimizeUiState(OptimizeScreen.OPTIONS, view, run = OptimizationRun("r", listOf(option), emptyList()), optionId = "o1", chosen = setOf("a1", "a2")))
        compose.setContent { SmartShoppingTheme { OptimizeContent(state, refs, { actions += it }) } }
        compose.onNodeWithText("Phương án 1: 150.000 ₫").assertIsDisplayed(); compose.onNodeWithText("Tiết kiệm 110.000 ₫ · 1 nơi mua", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Mua Gạo ST25 tại WinMart (200.000 ₫ → 150.000 ₫)").assertIsDisplayed()
        compose.onNodeWithText("Bỏ Bánh quy (60.000 ₫)").performClick(); assertEquals(OptimizeAction.Toggle("a1"), actions.last())
        compose.onNodeWithText("Thuận tiện").performClick(); assertEquals(OptimizeAction.Mode("CONVENIENT"), actions.last())
        compose.onNodeWithText("Dùng vị trí hiện tại để tính thời gian đi").performClick(); assertEquals(OptimizeAction.Locate, actions.last())
        compose.onNodeWithText("Áp dụng 2 thay đổi").performClick(); assertEquals(OptimizeAction.Accept, actions.last())
        compose.runOnIdle { state = state.copy(chosen = setOf("a2"), confirm = true) }
        compose.onNodeWithText("Đổi món thiết yếu?").assertIsDisplayed(); compose.onNodeWithText("Đồng ý đổi").performClick(); assertEquals(OptimizeAction.ConfirmEssential, actions.last())
        compose.runOnIdle { state = state.copy(chosen = emptySet(), confirm = false) }
        compose.onNodeWithText("Chọn thay đổi muốn áp dụng").assertIsNotEnabled()
    }
}
