package com.toked.smartshopping.shopping

import com.toked.smartshopping.auth.AuthApi
import com.toked.smartshopping.auth.AuthFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Duration
import java.time.LocalDate

/** STORE-01/02 with a fake gateway; the API contract with MockWebServer. */
@OptIn(ExperimentalCoroutinesApi::class)
class StoreControllerTest {
    private val here = GeoPoint(10.5, 106.5)
    private val mine = PlanStore("s1", null, "Cô Ba", "Hẻm 3", true, here, 4)
    private val eggs = StoreProduct("p1", "Trứng gà", true, "food", null, "chục", true, null)
    private inner class Gateway : PlanGateway {
        val stores = mutableListOf<Pair<String?, PlanMutation>>(); val products = mutableListOf<Pair<String?, PlanMutation>>(); val prices = mutableListOf<PlanMutation>()
        val removed = mutableListOf<Pair<Int, Boolean>>(); val lookups = mutableListOf<GeoPoint>()
        var failure: Exception? = null; var version = 4; var listed = mine
        override suspend fun planMaxStores() = 3
        override suspend fun planReferences(kind: String, cursor: String?) = PlanReferencePage(listOf(PlanReference("food", "Thực phẩm", "ACTIVE"), PlanReference("old", "Cũ", "INACTIVE")), null)
        override suspend fun planStores(retailerId: String?, query: String, cursor: String?) = PlanStorePage(emptyList(), null, emptyList(), emptyList())
        override suspend fun planStore(id: String) = mine
        override suspend fun plans(cursor: String?) = PlanPage(emptyList(), null)
        override suspend fun plan(id: String): ShoppingPlanView = throw AuthFailure.Network()
        override suspend fun savePlan(mutation: PlanMutation): ShoppingPlanView = throw AuthFailure.Network()
        override suspend fun addressAt(point: GeoPoint): AddressOption? { lookups += point; return AddressOption("Số ${lookups.size}", point) }
        override suspend fun storeCatalog(storeId: String, query: String, cursor: String?) = StoreCatalogPage(listed.copy(version = version), listOf(eggs), null, emptyList())
        private fun check() { failure?.let { failure = null; throw it } }
        override suspend fun saveStore(storeId: String?, mutation: PlanMutation): PlanStore { stores += storeId to mutation; check(); return mine.copy(name = JSONObject(mutation.body).getString("name"), version = 5) }
        override suspend fun saveStoreProduct(storeId: String, productId: String?, mutation: PlanMutation): StoreProductChange { products += productId to mutation; check(); return StoreProductChange(5, eggs.copy(id = productId ?: "p2")) }
        override suspend fun setStoreOffer(storeId: String, productId: String, mutation: PlanMutation): StoreProductChange { prices += mutation; check(); return StoreProductChange(6, eggs) }
        override suspend fun removeStoreProduct(storeId: String, productId: String, version: Int, offerOnly: Boolean): Int { removed += version to offerOnly; check(); return version + 1 }
        val deleted = mutableListOf<Pair<String, Int>>()
        override suspend fun deleteStore(storeId: String, version: Int) { deleted += storeId to version; check() }
    }
    private fun TestScope.controller(g: Gateway, saved: (PlanStore) -> Unit = {}) = StoreController(g, backgroundScope + UnconfinedTestDispatcher(testScheduler), saved, {})

    @Test fun newStoreAsksAboutNearbyOnesAndKeepsATypedAddress() = runTest {
        val g = Gateway(); val saved = mutableListOf<String>(); val c = controller(g) { saved += it.name }
        c.onAction(StoreAction.New(here)); assertEquals("Số 1", c.state.value.place!!.address); assertFalse(c.state.value.place!!.valid)
        c.onAction(StoreAction.Place(c.state.value.place!!.copy(location = GeoPoint(10.6, 106.5)))); assertEquals("a found address follows the pin", "Số 2", c.state.value.place!!.address)
        c.onAction(StoreAction.Place(c.state.value.place!!.copy(name = " Cô Tư ", address = "Chợ Lớn"))); c.onAction(StoreAction.Place(c.state.value.place!!.copy(location = here)))
        assertEquals("a typed address stays", "Chợ Lớn", c.state.value.place!!.address); assertEquals(2, g.lookups.size)
        g.failure = AuthFailure.Http(409, "DUPLICATE_STORE", emptyMap(), null, mapOf("candidates" to """[{"id":"s9","retailer_id":null,"name":"Cô Ba","address":null,"visibility":"PRIVATE","location":null,"version":1}]"""))
        c.onAction(StoreAction.SaveStore()); assertEquals(listOf("s9"), c.state.value.candidates.map { it.id }); assertNull(c.state.value.error); assertNotNull(c.state.value.place)
        c.onAction(StoreAction.SaveStore(confirmDuplicate = true))
        val body = JSONObject(g.stores.last().second.body); assertTrue(body.getBoolean("confirm_duplicate")); assertEquals("Cô Tư", body.getString("name")); assertFalse(body.has("expected_version"))
        assertNotEquals(g.stores[0].second.key, g.stores[1].second.key)
        assertEquals(listOf("Cô Tư"), saved); assertNull(c.state.value.place); assertEquals(5, c.state.value.store!!.version)
    }

    @Test fun unconfirmedRequestKeepsItsKeyAndAConflictReloadsTheVersion() = runTest {
        val g = Gateway(); val c = controller(g)
        c.onAction(StoreAction.Open(mine, listOf("food"))); assertEquals(listOf("p1"), c.state.value.items.map { it.id })
        c.onAction(StoreAction.EditProduct(null)); assertEquals("the Plan's category is preselected", "food", c.state.value.product!!.categoryId)
        assertEquals("inactive categories are not offered", listOf("food"), c.state.value.categories.map { it.id })
        c.onAction(StoreAction.Item(c.state.value.product!!.copy(name = "Rau", unit = "bó", packageSize = "0"))); c.onAction(StoreAction.SaveProduct); assertTrue(g.products.isEmpty())
        c.onAction(StoreAction.Item(c.state.value.product!!.copy(packageSize = "0,5")))
        g.failure = AuthFailure.Network(); c.onAction(StoreAction.SaveProduct); assertNotNull(c.state.value.error); assertNotNull("the form stays", c.state.value.product)
        g.version = 7; g.failure = AuthFailure.Http(409, "VERSION_CONFLICT", emptyMap(), null, emptyMap()); c.onAction(StoreAction.SaveProduct)
        assertEquals("same intent, same key", g.products[0].second, g.products[1].second); assertEquals("0.5", JSONObject(g.products[0].second.body).getString("package_size"))
        c.onAction(StoreAction.SaveProduct); assertEquals(7, JSONObject(g.products[2].second.body).getInt("expected_version")); assertNotEquals(g.products[1].second.key, g.products[2].second.key)
        assertNull(c.state.value.product); assertEquals(listOf("p1", "p2"), c.state.value.items.map { it.id }); assertEquals(5, c.state.value.store!!.version)
    }

    @Test fun priceKeepsItsDateAndChainStoresStayReadOnly() = runTest {
        val g = Gateway(); val c = controller(g)
        c.onAction(StoreAction.Open(mine)); c.onAction(StoreAction.EditPrice(eggs)); val form = c.state.value.price!!
        listOf("", "0", "35.000", "-1").forEach { assertFalse(it, form.copy(amount = it).valid) }
        assertEquals("a price seen today is observed now", form.openedAt, form.observedAt)
        val old = form.copy(amount = "35000", date = LocalDate.now().minusDays(3)); assertTrue(Duration.between(old.observedAt, form.openedAt).toHours() in 48..96)
        c.onAction(StoreAction.Price(old.copy(inStock = false))); c.onAction(StoreAction.SavePrice)
        with(JSONObject(g.prices.single().body)) { assertEquals("35000", getString("price")); assertEquals(old.observedAt.toString(), getString("observed_at")); assertEquals("OUT_OF_STOCK", getString("stock_status")) }
        c.onAction(StoreAction.AskRemove(eggs)); c.onAction(StoreAction.ConfirmRemove); assertEquals(listOf(6 to false), g.removed); assertTrue(c.state.value.items.isEmpty())
        g.listed = mine.copy(private = false, retailerId = "r1"); c.onAction(StoreAction.Open(g.listed))
        listOf(StoreAction.EditStore, StoreAction.EditProduct(null), StoreAction.EditPrice(eggs), StoreAction.AskRemove(eggs)).forEach(c::onAction)
        with(c.state.value) { assertNull(place); assertNull(product); assertNull(price); assertNull(removing) }
    }

    @Test fun deletingAStoreAsksFirstAndSaysWhenAPlanStillUsesIt() = runTest {
        val g = Gateway(); val gone = mutableListOf<String>()
        val c = StoreController(g, backgroundScope + UnconfinedTestDispatcher(testScheduler), {}, {}, { gone += it.id })
        c.onAction(StoreAction.Open(mine)); c.onAction(StoreAction.EditStore); c.onAction(StoreAction.ConfirmDelete); assertTrue("asks first", g.deleted.isEmpty())
        c.onAction(StoreAction.AskDelete); c.onAction(StoreAction.Back); assertFalse(c.state.value.deleting); assertNotNull(c.state.value.place)
        c.onAction(StoreAction.AskDelete); g.failure = AuthFailure.Http(409, "STORE_IN_USE", emptyMap(), null); c.onAction(StoreAction.ConfirmDelete)
        assertTrue(c.state.value.error!!.contains("kế hoạch chưa hoàn tất")); assertTrue(c.state.value.open); assertTrue(gone.isEmpty())
        g.failure = AuthFailure.Http(429, "RATE_LIMITED", emptyMap(), 12); c.onAction(StoreAction.ConfirmDelete); assertTrue(c.state.value.error!!.contains("12 giây"))
        c.onAction(StoreAction.ConfirmDelete); assertEquals("s1" to 4, g.deleted.last()); assertEquals(listOf("s1"), gone); assertFalse(c.state.value.open); assertFalse(c.state.value.busy)
        c.onAction(StoreAction.Open(mine)); c.onAction(StoreAction.AskDelete); g.failure = AuthFailure.Http(404, "RESOURCE_NOT_FOUND", emptyMap(), null); c.onAction(StoreAction.ConfirmDelete)
        assertEquals("already deleted counts as deleted", 2, gone.size); assertFalse(c.state.value.open)
        g.listed = mine.copy(private = false, retailerId = "r1"); c.onAction(StoreAction.Open(g.listed)); c.onAction(StoreAction.AskDelete); assertFalse("a chain Store", c.state.value.deleting)
    }

    @Test fun apiContract() = runBlocking {
        MockWebServer().use { server -> server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val api = AuthApi("http://127.0.0.1:${server.port}/api/v1/", true)
            val store = """{"id":"s1","retailer_id":null,"name":"Cô Ba","address":null,"location":{"latitude":10.5,"longitude":106.5},"source":"USER","visibility":"PRIVATE","can_edit":true,"version":2}"""
            val offer = """{"ref":{"kind":"PRIVATE","id":"p1"},"version":"user_1","product":null,"store_product_id":"p1","retailer_id":null,"store_id":"s1","currency":"VND","price":"35000","source":"USER",
                "observed_at":"2026-12-23T01:00:00Z","price_scope":"USER_ENTERED","freshness":"FRESH","stock_status":"IN_STOCK","confidence":null,"list_price":null,"promotion":null,"unit_price":null,"warnings":[]}"""
            val item = """{"id":"p1","store_id":"s1","product_id":null,"custom_name":"Trứng gà","name":"Trứng gà","category_id":"food","package_size":"10","unit":"chục","status":"ACTIVE","offer":$offer,"store_version":3}"""
            server.enqueue(MockResponse().setBody("""{"data":{"store":$store,"items":[$item],"next_cursor":null,"status":"READY","warnings":[]}}"""))
            val page = api.storeCatalog("t", "s1", "trứng", null); val product = page.items.single()
            assertEquals("Trứng gà" to "chục", product.offer!!.product!!.name to product.offer!!.product!!.unit); assertTrue(page.store.private); assertTrue(product.custom)
            assertEquals("/api/v1/stores/s1/catalog?q=tr%E1%BB%A9ng&limit=50", server.takeRequest().path)
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"data":{"store_version":3,"item":${item.replace(offer, "null")}}}"""))
            assertNull("no price stays no price", api.saveStoreProduct("t", "s1", null, PlanMutation("k", "{}")).item.offer)
            server.takeRequest().let { assertEquals("POST /api/v1/private-stores/s1/products", "${it.method} ${it.path}"); assertEquals("k", it.getHeader("Idempotency-Key")) }
            server.enqueue(MockResponse().setBody("""{"data":{"store_version":4,"item":$item}}""")); assertEquals(4, api.removeStoreProduct("t", "s1", "p1", 3, true))
            server.takeRequest().let { assertEquals("DELETE /api/v1/private-stores/s1/products/p1/offer?expected_version=3", "${it.method} ${it.path}") }
            server.enqueue(MockResponse().setResponseCode(204)); api.deleteStore("t", "s1", 4)
            server.takeRequest().let { assertEquals("DELETE /api/v1/private-stores/s1?expected_version=4", "${it.method} ${it.path}"); assertNotNull(it.getHeader("Idempotency-Key")) }
            server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":{"code":"DUPLICATE_STORE","details":{"candidates":[$store]}}}"""))
            val failure = try { api.saveStore("t", null, PlanMutation("k2", "{}")); null } catch (e: AuthFailure.Http) { e }
            assertEquals("s1", PlanDecoders.candidates(failure!!.details["candidates"]).single().id)
        }
    }
}
