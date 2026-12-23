package com.toked.smartshopping.backend

import com.toked.smartshopping.backend.catalog.*
import com.toked.smartshopping.backend.map.*
import com.toked.smartshopping.backend.shopping.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.test.*

/** API-COMPARE-02 and API-OPT-01..03 over HTTP with an imported two-chain catalog. */
class OptimizationRunsTest {
    private lateinit var db: Database
    private lateinit var auth: AuthService
    private lateinit var account: AuthResult
    private lateinit var stranger: AuthResult
    private val one = "https://one.example.test"; private val two = "https://two.example.test"
    private val token get() = account.tokens.access_token
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
    private val provider = object : CatalogProvider {
        var values = emptyList<ProviderProduct>()
        override suspend fun products(query: CatalogQuery): ProviderPage {
            val matches = values.filter { query.site == null || it.website == query.site }
            return ProviderPage(matches.drop((query.page - 1) * query.limit).take(query.limit), matches.size.toLong(), query.page, query.limit, 0, emptyList())
        }
    }
    private fun named(id: String, name: String, site: String, price: String) = Instant.now().minusSeconds(60).epochSecond.toBigDecimal().let { seen ->
        ProviderProduct(id, id, name, site, "catalog-api", "$site/product/$id", emptyList(), "Brand", "sku-$id", "hộp", "1 hộp", "VND", price.toBigDecimal(), null, null, null, emptyList(), 0, "unknown",
            seen, seen, seen, false, listOf(ProviderCategory("food", "Thực phẩm", "$site/food", null)), false, emptyList()) }
    private fun import(vararg values: ProviderProduct) = runBlocking { provider.values = values.toList(); CatalogImporter(db, provider, Clock.systemUTC()).sync() }
    @Before fun setup() {
        db = Database("jdbc:postgresql://127.0.0.1:55432/auth00_test", "auth00_test", ""); db.migrate(); resetAuthTestData(db)
        auth = AuthService(db)
        account = auth.register("optimize-owner@example.com", "Optimize test password!", "Optimize test password!", null)
        stranger = auth.register("optimize-stranger@example.com", "Optimize test password!", "Optimize test password!", null)
    }
    @After fun close() { if (::db.isInitialized) db.close() }

    private suspend fun ApplicationTestBuilder.send(method: HttpMethod, path: String, body: String? = null, access: String = token) = client.request("/api/v1$path") {
        this.method = method; bearerAuth(access); if (method != HttpMethod.Get) header("Idempotency-Key", UUID.randomUUID().toString())
        body?.let { contentType(ContentType.Application.Json); setBody(it) }
    }
    private suspend fun HttpResponse.data(status: HttpStatusCode = HttpStatusCode.OK): JsonObject = bodyAsText().let { assertEquals(status, this.status, it); obj(it).getValue("data").jsonObject }
    private suspend fun HttpResponse.error(): Pair<Int, String> = status.value to obj(bodyAsText()).getValue("error").jsonObject.getValue("code").jsonPrimitive.content
    private inline fun <reified T> JsonObject.to(): T = Json.decodeFromJsonElement(this)

    private val map = object : MapProvider {
        var down = false
        override suspend fun places(name: String, center: Coordinate, radiusMeters: Int, limit: Int) = listOf(Place("p-$name", name, null, Coordinate(10.1, 106.0), 100.0))
        override suspend fun matrix(sources: List<Coordinate>, targets: List<Coordinate>, mode: String): List<List<Leg?>> =
            if (down) throw ProviderFailure(ProviderFailureCode.UNAVAILABLE) else sources.map { targets.map { Leg(1000.0, 300.0) } }
        override suspend fun route(waypoints: List<Coordinate>, mode: String) = error("no route is needed to compare options")
        override suspend fun geocode(query: String, bias: Coordinate?) = emptyList<Address>()
        override suspend fun reverseGeocode(point: Coordinate): Address? = null
    }

    @Test fun basketsOptionsAcceptAndStaleResults() = testApplication {
        application { authModule(auth, map = map) }
        val rice = named("rice1", "Gạo ST25 5kg", one, "200000"); val tea = named("tea1", "Trà xanh 100g", one, "50000"); val cake = named("cake1", "Bánh quy bơ", one, "60000")
        fun others(ricePrice: String = "150000") = arrayOf(named("rice2", "GẠO ST25 5 KG", two, ricePrice), named("tea2", "Trà xanh 200g", two, "10000"))
        import(rice, tea, cake, *others())
        val normal = CatalogNormalizer(Clock.systemUTC()); val first = normal.normalize(rice)!!; val second = normal.normalize(provider.values[3])!!
        val plans = auth.shoppingPlans(); val products = ProductService(db, auth, provider)
        val id = Json.decodeFromJsonElement<PlanView>(plans.create(token, "create", obj("""{"budget":"250000","currency":"VND","selections":[{"retailer_id":"${first.retailer.id}"},{"retailer_id":"${second.retailer.id}"}],
            "category_ids":["${first.categories.first().id}","${second.categories.first().id}"]}""")).data).plan.id
        ShoppingData(db, auth).mutate(token, MutationRequest("POST", "/plans/$id/test", "ready", JsonObject(emptyMap()))) {
            catalogState(parseId(id), 1, CatalogStatus.LOADING); catalogState(parseId(id), 2, CatalogStatus.READY); MutationResult(200) }
        assertEquals(422 to "EMPTY_LIST", send(HttpMethod.Get, "/plans/$id/basket-comparisons").error())
        var version = 3
        for ((name, priority) in listOf("Gạo ST25 5kg" to "ESSENTIAL", "Trà xanh 100g" to "RECOMMENDED", "Bánh quy bơ" to "OPTIONAL")) {
            val offer = products.catalog(token, id, CatalogFilter(query = name)).items.first { it.product!!.name == name }
            version = send(HttpMethod.Post, "/plans/$id/items", """{"expected_version":$version,"quantity":"1","priority":"$priority","offer_ref":{"kind":"CATALOG","id":"${offer.ref.id}"},"expected_offer_version":"${offer.version}"}""")
                .data(HttpStatusCode.Created).to<PlanView>().plan.version
        }
        val baskets = send(HttpMethod.Get, "/plans/$id/basket-comparisons").data().to<BasketComparison>()
        assertEquals(listOf("310000", null), baskets.baskets.map { it.total }); assertEquals("150000", baskets.baskets[1].known_subtotal)
        assertEquals(BasketCoverage(1, 3), baskets.baskets[1].coverage, "another size of the same tea is not the same item")
        assertEquals(404 to "RESOURCE_NOT_FOUND", send(HttpMethod.Get, "/plans/$id/basket-comparisons", access = stranger.tokens.access_token).error())

        suspend fun run(at: Int = version, mode: String = "CHEAPEST", start: String = "") = send(HttpMethod.Post, "/plans/$id/optimization-runs", """{"expected_version":$at,"mode":"$mode"$start}""")
        assertEquals(409 to "VERSION_CONFLICT", run(at = 1).error()); assertEquals(422, run(mode = "FASTEST").status.value)
        val created = run(start = ""","start_location":{"latitude":10.0,"longitude":106.0}"""); assertTrue(created.headers["Location"]!!.contains("/optimization-runs/"))
        val opened = created.data(HttpStatusCode.Accepted).to<PlanRun>(); val option = opened.result!!.to<OptimizationResult>().options.first()
        assertEquals("SUCCEEDED" to version, opened.status to opened.input_version)
        assertEquals(listOf(ActionKind.REMOVE_ITEM, ActionKind.REALLOCATE_STORE), option.actions.map { it.kind }); assertEquals("200000", option.budget_summary.selected_total)
        assertEquals(2 to 600.0, option.store_count to option.duration_seconds)
        assertEquals("310000", send(HttpMethod.Get, "/plans/$id").data().to<PlanView>().plan.budget_summary.selected_total, "a run changes nothing")
        assertEquals(opened, send(HttpMethod.Get, "/plans/$id/optimization-runs/${opened.id}").data().to<PlanRun>())
        map.down = true; assertNull(run(start = ""","start_location":{"latitude":10.0,"longitude":106.0}""").data(HttpStatusCode.Accepted).to<PlanRun>().result!!.to<OptimizationResult>().options.first().duration_seconds)

        val (drop, move) = option.actions.map { it.id }
        suspend fun accept(run: String = opened.id, actions: String = "\"$drop\",\"$move\"", confirmed: String = "\"$move\"", access: String = token) =
            send(HttpMethod.Post, "/plans/$id/optimization-runs/$run/accept", """{"expected_version":$version,"option_id":"${option.id}","action_ids":[$actions],"confirmed_essential_action_ids":[$confirmed]}""", access)
        assertEquals(404 to "RESOURCE_NOT_FOUND", accept(access = stranger.tokens.access_token).error())
        assertEquals(409 to "ESSENTIAL_CONFIRMATION_REQUIRED", accept(confirmed = "").error())
        assertEquals(422, accept(actions = "\"nope\"").status.value); assertEquals(422, accept(actions = "").status.value)
        import(rice, tea, cake, *others("151000"))
        assertEquals(409 to "RESULT_STALE", accept().error(), "the price behind the option changed")
        val part = accept(actions = "\"$drop\"", confirmed = "").data().to<PlanView>()
        assertEquals("250000", part.plan.budget_summary.selected_total); assertEquals(2, part.items.size)
        assertEquals("INVALIDATED" to null, send(HttpMethod.Get, "/plans/$id/optimization-runs/${opened.id}").data().to<PlanRun>().let { it.status to it.result })
        version = part.plan.version; assertEquals(409 to "RESULT_STALE", accept().error())

        val again = run().data(HttpStatusCode.Accepted).to<PlanRun>(); val next = again.result!!.to<OptimizationResult>().options.first().actions.single()
        val moved = accept(again.id, "\"${next.id}\"", "\"${next.id}\"").data().to<PlanView>()
        assertEquals("201000", moved.plan.budget_summary.selected_total); val bought = moved.items.first { it.priority == Priority.ESSENTIAL }
        assertEquals(second.retailer.id, bought.selected_price_snapshot!!.retailer_id); assertEquals(bought.product_id, bought.selected_price_snapshot!!.product!!.id)
        assertEquals("NO_VALID_OPTIONS", run(moved.plan.version).data(HttpStatusCode.Accepted).to<PlanRun>().result!!.to<OptimizationResult>().warnings.single().code)
        assertEquals(204, send(HttpMethod.Delete, "/plans/$id?expected_version=${moved.plan.version}").status.value, "a Draft with runs can still be deleted")
    }
}
