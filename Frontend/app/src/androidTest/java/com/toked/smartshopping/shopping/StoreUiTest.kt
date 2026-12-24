package com.toked.smartshopping.shopping

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.toked.smartshopping.ui.theme.SmartShoppingTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.math.BigDecimal

/** STORE-01/02 screens with fixed state; no backend needed. */
class StoreUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val mine = PlanStore("s1", null, "Tạp hóa Cô Ba", "12 Hẻm 3", true, GeoPoint(10.5, 106.5))
    private fun offer(id: String, name: String) = Offer(OfferRef("PRIVATE", id), "user_1", Product(id, name, "food", "chục", Quantity.parse("1"), null, null, null, null), id, null, "s1", "VND",
        Money("VND", BigDecimal("35000")), "USER", "2026-12-23T01:00:00Z", "USER_ENTERED", "FRESH", "IN_STOCK", null, null, null, null, emptyList())
    private val eggs = StoreProduct("p1", "Trứng gà", true, "food", null, "chục", true, offer("p1", "Trứng gà"))
    private val broom = StoreProduct("p2", "Chổi", true, "home", null, "cái", true, offer("p2", "Chổi"))
    private val salt = StoreProduct("p3", "Muối", true, "food", null, "gói", true, null)
    private val categories = listOf(PlanReference("food", "Thực phẩm", "ACTIVE"), PlanReference("home", "Gia dụng", "ACTIVE"))

    @Test fun fromAPlanOnlyPricedProductsOfItsCategoriesCanBeAdded() {
        val actions = mutableListOf<CatalogAction>()
        compose.setContent { SmartShoppingTheme { StoreContent(StoreUiState(store = mine, items = listOf(eggs, broom, salt), planCategories = listOf("food")), {}, PlanUiState(), onCatalogAction = { actions += it }) } }
        val list = compose.onNodeWithTag("store-products")
        list.performScrollToNode(hasText("Chổi")); compose.onNodeWithText("Ngoài nhóm hàng của kế hoạch").assertExists()
        list.performScrollToNode(hasText("Muối")); compose.onNodeWithText("Cần có giá mới thêm được vào danh sách").assertExists(); compose.onNodeWithText("Chưa có giá").assertExists()
        list.performScrollToNode(hasText("Thêm vào danh sách")); compose.onAllNodesWithText("Thêm vào danh sách").assertCountEquals(1)
        compose.onNodeWithText("Thêm vào danh sách").performClick(); assertEquals(CatalogAction.Add(eggs.offer!!), actions.single())
    }
    @Test fun ownerEditsProductsAndPrices() {
        var state by mutableStateOf(StoreUiState(store = mine, items = listOf(eggs), categories = categories)); val actions = mutableListOf<StoreAction>()
        compose.setContent { SmartShoppingTheme { StoreContent(state, { actions += it }, PlanUiState()) } }
        compose.onNodeWithText("Thêm vào danh sách").assertDoesNotExist()
        compose.onNodeWithText("Sửa giá").performClick(); assertEquals(StoreAction.EditPrice(eggs), actions.last())
        compose.runOnIdle { state = state.copy(product = ProductForm()) }
        compose.onNodeWithText("Lưu món").assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(product = ProductForm(name = "Rau", unit = "bó", categoryId = "food")) }
        compose.onNodeWithText("Gia dụng").performScrollTo().performClick(); assertEquals("home", (actions.last() as StoreAction.Item).form.categoryId)
        compose.onNodeWithText("Lưu món").performClick(); assertEquals(StoreAction.SaveProduct, actions.last())
        compose.runOnIdle { state = state.copy(product = null, price = PriceForm(eggs, "35.000")) }
        compose.onNodeWithText("Lưu giá").assertIsNotEnabled()
        compose.runOnIdle { state = state.copy(price = PriceForm(eggs, "35000")) }
        compose.onNodeWithText("Ngày thấy giá:", substring = true).performClick(); compose.onNodeWithText("Chọn").assertIsDisplayed().performClick()
        compose.onNodeWithText("Lưu giá").performClick(); assertEquals(StoreAction.SavePrice, actions.last())
    }
    @Test fun deletingAStoreIsConfirmedAndExplained() {
        var state by mutableStateOf(StoreUiState(store = mine, place = StoreForm(mine.location!!, mine.name))); val actions = mutableListOf<StoreAction>()
        compose.setContent { SmartShoppingTheme { StoreContent(state, { actions += it }, PlanUiState()) } }
        compose.onNodeWithText("Xóa cửa hàng").performScrollTo().performClick(); assertEquals(StoreAction.AskDelete, actions.last())
        compose.runOnIdle { state = state.copy(deleting = true, error = "Cửa hàng đang nằm trong kế hoạch.") }
        compose.onNodeWithText("Xóa Tạp hóa Cô Ba?").assertIsDisplayed(); compose.onNodeWithText("Cửa hàng đang nằm trong kế hoạch.").assertIsDisplayed()
        compose.onNodeWithText("Xóa hẳn").performClick(); assertEquals(StoreAction.ConfirmDelete, actions.last())
        compose.onNodeWithText("Giữ lại").performClick(); assertEquals(StoreAction.Back, actions.last())
        compose.runOnIdle { state = StoreUiState(place = StoreForm(mine.location!!)) }; compose.onNodeWithText("Xóa cửa hàng").assertDoesNotExist()
    }
    @Test fun largestTextInTheDarkThemeKeepsEveryActionReachable() {
        val base = StoreUiState(store = mine, items = listOf(eggs, salt), categories = categories, planCategories = listOf("food")); var state by mutableStateOf(base)
        compose.setContent { LargeDark { StoreContent(state, {}, PlanUiState()) } }
        val list = compose.onNodeWithTag("store-products")
        compose.assertNoCutText("large-store", mine.name)
        list.performScrollToNode(hasText("Thêm vào danh sách")); compose.onNodeWithText("Thêm vào danh sách").assertIsDisplayed(); compose.assertNoCutText("large-store-product", mine.name)
        fun show(name: String, next: StoreUiState, vararg reachable: String) {
            compose.runOnIdle { state = next }
            reachable.forEach { compose.onNodeWithText(it).performScrollTo().assertIsDisplayed() }
            compose.assertNoCutText(name, mine.name)
        }
        show("large-product-dialog", base.copy(product = ProductForm("p1", "Trứng gà", "food", "chục", "10")), "Đang bán", "Thực phẩm"); compose.onNodeWithText("Lưu món").assertIsDisplayed()
        show("large-price-dialog", base.copy(price = PriceForm(eggs, "35000")), "Còn hàng", "Xóa giá này"); compose.onNodeWithText("Lưu giá").assertIsDisplayed()
        show("large-remove-dialog", base.copy(removing = eggs)); compose.onNodeWithText("Xóa món").assertIsDisplayed()
        show("large-store-form", base.copy(place = StoreForm(mine.location!!, mine.name, mine.address!!)), "Xóa cửa hàng"); compose.onNodeWithText("Lưu cửa hàng").assertIsDisplayed()
        show("large-delete-dialog", state.copy(deleting = true)); compose.onNodeWithText("Xóa hẳn").assertIsDisplayed()
    }
    @Test fun chainStoresAreReadOnly() {
        compose.setContent { SmartShoppingTheme { StoreContent(StoreUiState(store = mine.copy(retailerId = "r1", private = false, name = "WinMart Lê Lợi"), items = listOf(eggs),
            warnings = listOf("Giá theo chuỗi, chưa xác nhận riêng cho chi nhánh.")), {}, PlanUiState()) } }
        compose.onNodeWithText("Giá theo chuỗi, chưa xác nhận riêng cho chi nhánh.").assertIsDisplayed()
        listOf("+ Thêm món bán ở đây", "Sửa giá", "Sửa món", "Xóa").forEach { compose.onNodeWithText(it).assertDoesNotExist() }
        compose.onNodeWithContentDescription("Sửa cửa hàng").assertDoesNotExist()
    }
    @Test fun nearbyStoreIsOfferedBeforeCreatingAnother() {
        val actions = mutableListOf<StoreAction>()
        compose.setContent { SmartShoppingTheme { StoreContent(StoreUiState(place = StoreForm(GeoPoint(10.5, 106.5), "Cô Tư"), candidates = listOf(mine)), { actions += it }, PlanUiState()) } }
        compose.onNodeWithText("Tạp hóa Cô Ba", substring = true).performClick(); assertEquals(StoreAction.Open(mine), actions.last())
        compose.onNodeWithText("Vẫn tạo mới").performClick(); assertEquals(StoreAction.SaveStore(confirmDuplicate = true), actions.last())
    }
}
