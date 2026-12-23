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
