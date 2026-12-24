package com.toked.smartshopping.backend

import com.toked.smartshopping.backend.map.*
import com.toked.smartshopping.backend.shopping.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.UUID
import kotlin.test.*

/** STORE-01/02 over HTTP: ownership, duplicates, the owner's catalog, and using its prices in a Plan, a route and a Session. */
class PrivateStoresTest {
    private lateinit var db: Database
    private lateinit var auth: AuthService
    private lateinit var account: AuthResult
    private lateinit var stranger: AuthResult
    private val token get() = account.tokens.access_token
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
    @Before fun setup() {
        db = Database("jdbc:postgresql://127.0.0.1:55432/auth00_test", "auth00_test", ""); db.migrate(); resetAuthTestData(db)
        auth = AuthService(db)
        account = auth.register("store-owner@example.com", "Store test password!", "Store test password!", null)
        stranger = auth.register("store-stranger@example.com", "Store test password!", "Store test password!", null)
        seedPlanReferences(db)
    }
    @After fun close() { if (::db.isInitialized) db.close() }

    private suspend fun ApplicationTestBuilder.send(method: HttpMethod, path: String, body: String? = null, access: String = token) = client.request("/api/v1$path") {
        this.method = method; bearerAuth(access); if (method != HttpMethod.Get) header("Idempotency-Key", UUID.randomUUID().toString())
        body?.let { contentType(ContentType.Application.Json); setBody(it) }
    }
    private suspend fun HttpResponse.data(status: HttpStatusCode = HttpStatusCode.OK): JsonObject = bodyAsText().let { assertEquals(status, this.status, it); obj(it).getValue("data").jsonObject }
    private suspend fun HttpResponse.error(): Pair<Int, String> = status.value to obj(bodyAsText()).getValue("error").jsonObject.getValue("code").jsonPrimitive.content
    private inline fun <reified T> JsonObject.to(): T = Json.decodeFromJsonElement(this)
    private suspend fun ApplicationTestBuilder.store(name: String = "Tạp hóa Cô Ba", lat: Double = 10.5) =
        send(HttpMethod.Post, "/private-stores", """{"name":"$name","location":{"latitude":$lat,"longitude":106.5}}""").data(HttpStatusCode.Created).to<StoreSnapshot>()
    private suspend fun ApplicationTestBuilder.product(store: StoreSnapshot, version: Int, name: String = "Trứng gà ta", unit: String = "chục", category: String = "plan-food", size: String? = null) =
        send(HttpMethod.Post, "/private-stores/${store.id}/products", """{"expected_version":$version,"custom_name":"$name","category_id":"$category","unit":"$unit"${if (size == null) "" else ",\"package_size\":\"$size\""}}""").data(HttpStatusCode.Created).to<StoreProductChange>()
    private suspend fun ApplicationTestBuilder.price(store: StoreSnapshot, product: String, version: Int, amount: String, observed: Instant = Instant.now(), stock: String = "IN_STOCK") =
        send(HttpMethod.Put, "/private-stores/${store.id}/products/$product/offer", """{"expected_version":$version,"price":"$amount","currency":"VND","observed_at":"$observed","stock_status":"$stock"}""")

    @Test fun onlyTheOwnerSeesAndChangesAPrivateStore() = testApplication {
        application { authModule(auth) }
        val mine = store()
        assertEquals("USER", mine.source); assertEquals("PRIVATE", mine.visibility); assertTrue(mine.can_edit); assertNull(mine.retailer_id)
        // 0.0004 degrees is about 44 m; another User's private Store never shows up as a candidate.
        val duplicate = send(HttpMethod.Post, "/private-stores", """{"name":"Quán khác","location":{"latitude":10.5004,"longitude":106.5}}""")
        val text = duplicate.bodyAsText(); assertEquals(409, duplicate.status.value)
        obj(text).getValue("error").jsonObject.let { e -> assertEquals("DUPLICATE_STORE", e["code"]!!.jsonPrimitive.content)
            assertEquals(mine.id, e["details"]!!.jsonObject["candidates"]!!.jsonArray.single().jsonObject["id"]!!.jsonPrimitive.content) }
        assertEquals(201, send(HttpMethod.Post, "/private-stores", """{"name":"Quán khác","location":{"latitude":10.5004,"longitude":106.5},"confirm_duplicate":true}""").status.value)
        assertEquals(201, send(HttpMethod.Post, "/private-stores", """{"name":"Của người khác","location":{"latitude":10.5,"longitude":106.5}}""", stranger.tokens.access_token).status.value)
        assertEquals(422, send(HttpMethod.Post, "/private-stores", """{"name":"Sai","location":{"latitude":95,"longitude":106.5}}""").status.value)
        assertEquals(400 to "UNKNOWN_FIELD", send(HttpMethod.Post, "/private-stores", """{"name":"Sai","location":{"latitude":1,"longitude":1},"owner_id":"x"}""").error())

        val other = stranger.tokens.access_token
        assertEquals(404 to "RESOURCE_NOT_FOUND", send(HttpMethod.Get, "/stores/${mine.id}", access = other).error())
        assertEquals(404 to "RESOURCE_NOT_FOUND", send(HttpMethod.Get, "/stores/${mine.id}/catalog", access = other).error())
        assertEquals(404 to "RESOURCE_NOT_FOUND", send(HttpMethod.Patch, "/private-stores/${mine.id}", """{"expected_version":1,"name":"Chiếm"}""", other).error())
        assertEquals(404 to "RESOURCE_NOT_FOUND", send(HttpMethod.Post, "/private-stores/${mine.id}/products", """{"expected_version":1,"custom_name":"x","category_id":"plan-food","unit":"cái"}""", other).error())
        assertEquals(403 to "READ_ONLY_STORE", send(HttpMethod.Patch, "/private-stores/plan-branch-a", """{"expected_version":1,"name":"Đổi"}""").error())
        assertEquals(403 to "READ_ONLY_STORE", send(HttpMethod.Post, "/private-stores/plan-branch-a/products", """{"expected_version":1,"custom_name":"x","category_id":"plan-food","unit":"cái"}""").error())

        val renamed = send(HttpMethod.Patch, "/private-stores/${mine.id}", """{"expected_version":1,"name":"Cô Ba mới","address":"12 Hẻm 3"}""").data().to<StoreSnapshot>()
        assertEquals(Triple("Cô Ba mới", "12 Hẻm 3", 2), Triple(renamed.name, renamed.address, renamed.version)); assertEquals(mine.location, renamed.location)
        assertEquals(409 to "VERSION_CONFLICT", send(HttpMethod.Patch, "/private-stores/${mine.id}", """{"expected_version":1,"name":"Cũ"}""").error())
    }

    @Test fun ownerManagesProductsAndPrices() = testApplication {
        application { authModule(auth) }
        val store = store(); val eggs = product(store, 1)
        assertEquals(2, eggs.store_version); assertNull(eggs.item.offer, "a new product has no price, not a zero one"); assertEquals("ACTIVE", eggs.item.status)
        assertEquals(409 to "DUPLICATE_ITEM", send(HttpMethod.Post, "/private-stores/${store.id}/products", """{"expected_version":2,"custom_name":"TRứNG Gà TA","category_id":"plan-food","unit":"chục"}""").error())
        assertEquals(422, send(HttpMethod.Post, "/private-stores/${store.id}/products", """{"expected_version":2,"custom_name":"Bánh","category_id":"plan-old","unit":"gói"}""").status.value)

        assertEquals(422, price(store, eggs.item.id, 2, "35000", Instant.now().plusSeconds(3600)).status.value, "a price cannot be observed in the future")
        assertEquals(422, price(store, eggs.item.id, 2, "35000.5").status.value)
        val priced = price(store, eggs.item.id, 2, "35000").data().to<StoreProductChange>().item.offer!!
        assertEquals(Triple("USER", PriceScope.USER_ENTERED, "35000"), Triple(priced.source, priced.price_scope, priced.price)); assertEquals(Freshness.FRESH, priced.freshness)
        val old = price(store, eggs.item.id, 3, "34000", Instant.now().minusSeconds(8 * 86400)).data().to<StoreProductChange>().item.offer!!
        assertEquals(Freshness.EXPIRED, old.freshness); assertNotEquals(priced.version, old.version)

        val edited = send(HttpMethod.Patch, "/private-stores/${store.id}/products/${eggs.item.id}", """{"expected_version":4,"status":"INACTIVE","package_size":"10"}""").data().to<StoreProductChange>()
        assertEquals("INACTIVE" to "10", edited.item.status to edited.item.package_size)
        val listed = send(HttpMethod.Get, "/stores/${store.id}/catalog?q=tr%E1%BB%A9ng").data().to<StoreCatalog>()
        assertEquals(1, send(HttpMethod.Get, "/stores/${store.id}/catalog?q=TRUNG%20ga").data().to<StoreCatalog>().items.size, "accents and case do not matter")
        assertEquals(CatalogStatus.READY, listed.status); assertEquals(eggs.item.id, listed.items.single().id); assertEquals(5, listed.store.version)
        assertEquals(CatalogStatus.EMPTY, send(HttpMethod.Get, "/stores/${store.id}/catalog?category_id=plan-home").data().to<StoreCatalog>().status)

        assertNull(send(HttpMethod.Delete, "/private-stores/${store.id}/products/${eggs.item.id}/offer?expected_version=5").data().to<StoreProductChange>().item.offer)
        assertEquals(eggs.item.id, send(HttpMethod.Delete, "/private-stores/${store.id}/products/${eggs.item.id}?expected_version=6").data().to<StoreProductRemoval>().removed_product_id)
        assertEquals(404 to "RESOURCE_NOT_FOUND", send(HttpMethod.Delete, "/private-stores/${store.id}/products/${eggs.item.id}?expected_version=7").error())
        assertEquals(CatalogStatus.EMPTY, send(HttpMethod.Get, "/stores/${store.id}/catalog").data().to<StoreCatalog>().status)
        val chain = send(HttpMethod.Get, "/stores/plan-branch-a/catalog").data().to<StoreCatalog>()
        assertFalse(chain.store.can_edit); assertEquals("RETAILER_PRICE_NOT_STORE_CONFIRMED", chain.warnings.single().code)
    }

    @Test fun privatePricesAreRecheckedAtFinalizeAndTheStoreIsAStop() = testApplication {
        val map = object : MapProvider {
            override suspend fun places(name: String, center: Coordinate, radiusMeters: Int, limit: Int): List<Place> = error("a private Store is never searched for")
            override suspend fun matrix(sources: List<Coordinate>, targets: List<Coordinate>, mode: String) = sources.map { targets.map { Leg(500.0, 90.0) } }
            override suspend fun route(waypoints: List<Coordinate>, mode: String) = RouteLine(List(waypoints.size - 1) { Leg(500.0, 90.0) }, waypoints.map { listOf(it.longitude, it.latitude) }, 500.0, 90.0)
            override suspend fun geocode(query: String, bias: Coordinate?) = emptyList<Address>()
            override suspend fun reverseGeocode(point: Coordinate): Address? = null
        }
        application { authModule(auth, map = map) }
        val store = store(); val eggs = product(store, 1, size = "10").item.id; val offer = price(store, eggs, 2, "35000").data().to<StoreProductChange>().item.offer!!
        val plans = auth.shoppingPlans(); val data = ShoppingData(db, auth)
        val draft = Json.decodeFromJsonElement<PlanView>(plans.create(token, UUID.randomUUID().toString(), obj("""{"budget":"500000","currency":"VND","selections":[{"retailer_id":null,"store_id":"${store.id}"}],"category_ids":["plan-food"]}""")).data)
        val id = draft.plan.id
        data.mutate(token, MutationRequest("POST", "/plans/$id/test", UUID.randomUUID().toString(), JsonObject(emptyMap()))) {
            val loading = catalogState(parseId(id), 1, CatalogStatus.LOADING); catalogState(parseId(id), loading.plan.version, CatalogStatus.EMPTY); MutationResult(200) }
        fun item(product: String, version: String, plan: Int) = """{"expected_version":$plan,"quantity":"2","offer_ref":{"kind":"PRIVATE","id":"$product"},"expected_offer_version":"$version"}"""
        val home = product(store, 3, "Chổi", "cái", "plan-home").item.id; val broom = price(store, home, 4, "20000").data().to<StoreProductChange>().item.offer!!
        assertEquals(422, send(HttpMethod.Post, "/plans/$id/items", item(home, broom.version, 3)).status.value, "category outside the Plan")
        val listed = send(HttpMethod.Post, "/plans/$id/items", item(eggs, offer.version, 3)).data(HttpStatusCode.Created).to<PlanView>()
        assertEquals("gói 10 chục", listed.items.single().unit, "the price is for the whole package")
        assertEquals("70000", listed.plan.budget_summary.selected_total); assertEquals(store.id, listed.items.single().selected_price_snapshot!!.store_id)

        price(store, eggs, 5, "40000").data()
        suspend fun review() = send(HttpMethod.Post, "/plans/$id/finalization-reviews", """{"expected_version":${listed.plan.version}}""").data(HttpStatusCode.Created).to<FinalizationReview>()
        val changed = review()
        assertEquals(listOf(listed.items.single().id), changed.price_changed_item_ids); assertEquals("80000", changed.view.plan.budget_summary.selected_total)
        suspend fun finalize(review: FinalizationReview, confirm: Boolean) = send(HttpMethod.Post, "/plans/$id/finalize", """{"expected_version":${listed.plan.version},"review_id":"${review.review_id}","confirm_price_changes":$confirm}""")
        assertEquals(409 to "PRICE_CONFIRMATION_REQUIRED", finalize(changed, false).error())
        send(HttpMethod.Patch, "/private-stores/${store.id}/products/$eggs", """{"expected_version":6,"status":"INACTIVE"}""").data()
        assertTrue(review().view.warnings.any { it.code == "OFFER_UNAVAILABLE" }, "a hidden product keeps the saved price and says so")
        assertEquals(409 to "OFFER_UNAVAILABLE", send(HttpMethod.Post, "/plans/$id/items", item(eggs, offer.version, listed.plan.version)).error())
        send(HttpMethod.Patch, "/private-stores/${store.id}/products/$eggs", """{"expected_version":7,"status":"ACTIVE"}""").data()
        finalize(review(), true).data()

        // The owner corrects the pin after finalizing: routes follow the current place.
        send(HttpMethod.Patch, "/private-stores/${store.id}", """{"expected_version":8,"location":{"latitude":10.51,"longitude":106.51}}""").data()
        val plan = plans.get(token, id); val start = """"start_location":{"latitude":10.4,"longitude":106.4}"""
        val candidates = send(HttpMethod.Get, "/plans/$id/route-candidates?latitude=10.4&longitude=106.4").data().to<RouteCandidates>().retailers.single()
        assertEquals(store.id to "Tạp hóa Cô Ba", candidates.retailer_id to candidates.name); assertEquals("PRIVATE_STORE", candidates.candidates.single().source)
        val run = send(HttpMethod.Post, "/plans/$id/route-runs", """{"expected_version":${plan.plan.version},"plan_revision":1,$start}""").data(HttpStatusCode.Accepted).to<RouteRun>()
        val stop = run.result!!.stops.single()
        assertNull(stop.retailer_id); assertEquals(store.id, stop.store_id); assertEquals(Coordinate(10.51, 106.51), stop.location)
        send(HttpMethod.Patch, "/private-stores/${store.id}", """{"expected_version":9,"location":{"latitude":10.52,"longitude":106.51}}""").data()
        assertEquals("INVALIDATED", plans.routeRun(token, id, run.id).status, "a moved store makes the unused route stale")

        val again = send(HttpMethod.Post, "/plans/$id/route-runs", """{"expected_version":${plan.plan.version},"plan_revision":1,$start}""").data(HttpStatusCode.Accepted).to<RouteRun>()
        val session = send(HttpMethod.Post, "/plans/$id/shopping-sessions", """{"expected_version":${plan.plan.version},"plan_revision":1,"route_id":"${again.id}"}""").data(HttpStatusCode.Created).to<SessionView>()
        assertEquals("40000", session.items.single().selected_price_snapshot!!.price)
        val milk = product(store, 10, "Sữa tươi", "hộp").item.id; val milkOffer = price(store, milk, 11, "8000").data().to<StoreProductChange>().item.offer!!
        val proposal = send(HttpMethod.Post, "/shopping-sessions/${session.id}/item-change-proposals", """{"expected_version":1,"kind":"ADD","offer_ref":{"kind":"PRIVATE","id":"$milk"},"expected_offer_version":"${milkOffer.version}","quantity":"1"}""").data(HttpStatusCode.Created).to<ItemChangeProposal>()
        assertFalse(proposal.route_recalculation_required, "the store is already on the route")
        send(HttpMethod.Delete, "/private-stores/${store.id}/products/$eggs?expected_version=12").data()
        assertEquals("40000", plans.session(token, session.id).items.single().selected_price_snapshot!!.price, "deleting a product keeps what was already chosen")

        assertEquals(409 to "STORE_IN_USE", send(HttpMethod.Delete, "/private-stores/${store.id}?expected_version=13").error())
        val open = plans.session(token, session.id); val left = open.items.joinToString(",") { "\"${it.id}\"" }
        send(HttpMethod.Post, "/shopping-sessions/${session.id}/complete", """{"expected_version":${open.version},"confirmed_skip_pending_ids":[$left]}""").data()
        assertEquals(204, send(HttpMethod.Delete, "/private-stores/${store.id}?expected_version=13").status.value)
        assertEquals(404 to "RESOURCE_NOT_FOUND", send(HttpMethod.Get, "/stores/${store.id}").error())
        assertEquals("Tạp hóa Cô Ba", plans.session(token, session.id).items.single().store_snapshot!!.name, "the finished Session keeps its snapshot")
        assertEquals(store.id, plans.get(token, id).plan.selections.single().store_id, "the finished Plan stays readable")
        store("Quán mới", 10.52); send(HttpMethod.Get, "/map/stores?limit=100").bodyAsText().let { assertFalse(store.id in it); assertTrue("Quán mới" in it) }
    }

    @Test fun anUnusedStoreIsDeletedWithItsProducts() = testApplication {
        application { authModule(auth) }
        val store = store(); price(store, product(store, 1).item.id, 2, "35000").data()
        assertEquals(404 to "RESOURCE_NOT_FOUND", send(HttpMethod.Delete, "/private-stores/${store.id}?expected_version=3", access = stranger.tokens.access_token).error())
        assertEquals(403 to "READ_ONLY_STORE", send(HttpMethod.Delete, "/private-stores/plan-branch-a?expected_version=1").error())
        assertEquals(409 to "VERSION_CONFLICT", send(HttpMethod.Delete, "/private-stores/${store.id}?expected_version=2").error())
        assertEquals(422, send(HttpMethod.Delete, "/private-stores/${store.id}").status.value)
        assertEquals(204, send(HttpMethod.Delete, "/private-stores/${store.id}?expected_version=3").status.value)
        for ((table, column) in listOf("shopping_stores" to "id", "shopping_store_products" to "store_id", "shopping_offers" to "store_id"))
            assertEquals(0, db.transaction { c -> query(c, "SELECT count(*) FROM $table WHERE $column=?", store.id).use { s -> s.executeQuery().use { it.next(); it.getInt(1) } } }, table)
    }

    @Test fun mapRequestsAreLimitedPerUserAndNotSharedWithSearch() = testApplication {
        application { authModule(auth) }
        suspend fun nearby(access: String) = send(HttpMethod.Post, "/map/geocode", """{"query":"Chợ Lớn"}""", access)
        repeat(30) { assertNotEquals(429, nearby(token).status.value) }
        val limited = nearby(token); assertEquals("RATE_LIMITED", limited.error().second); assertTrue(limited.headers["Retry-After"]!!.toInt() in 1..60)
        assertNotEquals(429, nearby(stranger.tokens.access_token).status.value, "another User has an own limit")
        assertEquals(200, send(HttpMethod.Get, "/map/stores").status.value, "the store list of the Plan form is not a map search")
    }
}
