package com.toked.smartshopping.backend

import com.toked.smartshopping.backend.catalog.*
import com.toked.smartshopping.backend.shopping.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.time.Clock
import java.time.Instant
import java.util.UUID
import kotlin.test.*

/** SUGGEST-01 over HTTP: purchase history first, then preferences, nothing avoided, nothing added without a choice. */
class SuggestionsTest {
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
    private fun named(id: String, name: String, site: String, price: String, brand: String = "Brand", category: String = "food", days: Long = 0) =
        Instant.now().minusSeconds(60 + days * 86400).epochSecond.toBigDecimal().let { seen ->
            ProviderProduct(id, id, name, site, "catalog-api", "$site/product/$id", emptyList(), brand, "sku-$id", "hộp", "1 hộp", "VND", price.toBigDecimal(), null, null, null, emptyList(), 0, "unknown",
                seen, seen, seen, false, listOf(ProviderCategory(category, "Nhóm $category", "$site/$category", null)), false, emptyList()) }
    private fun import(vararg values: ProviderProduct) = runBlocking { provider.values = values.toList(); CatalogImporter(db, provider, Clock.systemUTC()).sync() }
    private fun normal(value: ProviderProduct) = CatalogNormalizer(Clock.systemUTC()).normalize(value)!!
    @Before fun setup() {
        db = Database("jdbc:postgresql://127.0.0.1:55432/auth00_test", "auth00_test", ""); db.migrate(); resetAuthTestData(db)
        auth = AuthService(db)
        account = auth.register("suggest-owner@example.com", "Suggest test password!", "Suggest test password!", null)
        stranger = auth.register("suggest-stranger@example.com", "Suggest test password!", "Suggest test password!", null)
    }
    @After fun close() { if (::db.isInitialized) db.close() }

    private suspend fun ApplicationTestBuilder.send(method: HttpMethod, path: String, body: String? = null, access: String = token) = client.request("/api/v1$path") {
        this.method = method; bearerAuth(access); if (method != HttpMethod.Get) header("Idempotency-Key", UUID.randomUUID().toString())
        body?.let { contentType(ContentType.Application.Json); setBody(it) }
    }
    private suspend fun HttpResponse.data(status: HttpStatusCode = HttpStatusCode.OK): JsonObject = bodyAsText().let { assertEquals(status, this.status, it); obj(it).getValue("data").jsonObject }
    private suspend fun HttpResponse.error(): Pair<Int, String> = status.value to obj(bodyAsText()).getValue("error").jsonObject.getValue("code").jsonPrimitive.content
    private inline fun <reified T> JsonObject.to(): T = Json.decodeFromJsonElement(this)

    private fun plan(vararg from: ProviderProduct): String {
        val rows = from.map(::normal)
        val id = Json.decodeFromJsonElement<PlanView>(auth.shoppingPlans().create(token, UUID.randomUUID().toString(), buildJsonObject {
            put("budget", "100000"); put("currency", "VND")
            put("selections", JsonArray(rows.map { it.retailer.id }.distinct().map { buildJsonObject { put("retailer_id", it) } }))
            put("category_ids", JsonArray(rows.map { it.categories.first().id }.distinct().map(::JsonPrimitive)))
        }).data).plan.id
        ShoppingData(db, auth).mutate(token, MutationRequest("POST", "/plans/$id/test", "ready", JsonObject(emptyMap()))) {
            catalogState(parseId(id), 1, CatalogStatus.LOADING); catalogState(parseId(id), 2, CatalogStatus.READY); MutationResult(200) }
        return id
    }
    /** A stored purchase; HISTORY-01 itself is covered by ShoppingSessionsTest. */
    private fun bought(planId: String, revision: Int, vararg items: Triple<Product, String, ItemOutcome>) = db.transaction { c ->
        val session = UUID.randomUUID(); val history = UUID.randomUUID(); val plan = UUID.fromString(planId); val owner = UUID.fromString(account.user.id)
        val rows = items.map { (product, quantity, status) -> SessionItemSnapshot(UUID.randomUUID().toString(), null, product.id, product, null, product.category_id, null, null, null, null, quantity, product.unit,
            Priority.ESSENTIAL, null, status, ItemOrigin.INITIAL_PLAN) }
        execute(c, "INSERT INTO shopping_plan_revisions(plan_id,revision,finalized_at,payload) VALUES (?,?,CURRENT_TIMESTAMP,?::jsonb)", plan, revision,
            """{"plan":{"id":"$planId","revision":$revision},"items":[],"products":[],"stores":[],"allocations":[],"finalized_at":""}""")
        execute(c, "INSERT INTO shopping_sessions(id,plan_id,plan_revision,owner_id,version,status,currency,budget,initial_items) VALUES (?,?,?,?,1,'COMPLETED','VND',1,'[]'::jsonb)", session, plan, revision, owner)
        execute(c, "INSERT INTO shopping_history(id,session_id,owner_id,payload) VALUES (?,?,?,?::jsonb)", history, session, owner, Json.encodeToString(HistorySnapshot(history.toString(), session.toString(), planId, revision,
            rows, rows, "0", true, emptyList(), "VND", Instant.now().minusSeconds(100L - revision).toString(), emptyList())))
    }

    @Test fun historyThenPreferencesWithoutAvoidedOldOrListedGoods() = testApplication {
        application { authModule(auth) }
        val rice = named("rice1", "Gạo ST25 5kg", one, "60000"); val cheaper = named("rice2", "GẠO ST25 5 KG", two, "50000"); val milk = named("milk", "Sữa tươi 1L", one, "30000")
        val beer = named("beer", "Bia lon", one, "10000", brand = "Tránh"); val old = named("old", "Trứng cũ", one, "20000", days = 8); val listed = named("tea", "Trà xanh", one, "5000")
        val snacks = (1..3).map { named("snack$it", "Bánh số $it", two, "${it}000", category = "snack") }.toTypedArray(); val loved = named("loved", "Mứt dâu", one, "90000", brand = "Thích")
        import(rice, cheaper, milk, beer, old, listed, loved, *snacks)
        val id = plan(rice, cheaper, *snacks)
        fun product(value: ProviderProduct) = normal(value).product
        db.transaction { c ->
            execute(c, "INSERT INTO profiles(user_id) VALUES (?) ON CONFLICT DO NOTHING", UUID.fromString(account.user.id))
            execute(c, "UPDATE profiles SET preferred_brand_ids=ARRAY[?],avoided_brand_ids=ARRAY[?],preferred_category_ids=ARRAY[?] WHERE user_id=?",
                product(loved).brand_id, product(beer).brand_id, normal(snacks[0]).categories.first().id, UUID.fromString(account.user.id))
        }
        bought(id, 1, Triple(product(milk), "2", ItemOutcome.PURCHASED), Triple(product(rice), "1", ItemOutcome.PURCHASED), Triple(product(beer), "6", ItemOutcome.PURCHASED), Triple(product(old), "1", ItemOutcome.PURCHASED))
        bought(id, 2, Triple(product(rice), "3", ItemOutcome.PURCHASED), Triple(product(milk), "1", ItemOutcome.SKIPPED_AT_COMPLETION), Triple(product(listed), "1", ItemOutcome.PURCHASED))
        val tea = ProductService(db, auth, provider).catalog(token, id, CatalogFilter(query = "Trà xanh")).items.single()
        val view = send(HttpMethod.Post, "/plans/$id/items", """{"expected_version":3,"quantity":"1","offer_ref":{"kind":"CATALOG","id":"${tea.ref.id}"},"expected_offer_version":"${tea.version}"}""").data(HttpStatusCode.Created).to<PlanView>()

        suspend fun run(version: Int, access: String = token) = send(HttpMethod.Post, "/plans/$id/suggestion-runs", """{"expected_version":$version}""", access)
        val opened = run(view.plan.version).data(HttpStatusCode.Accepted).to<PlanRun>(); val list = opened.result!!.to<SuggestionResult>().suggestions
        assertEquals(listOf("GẠO ST25 5 KG" to "Đã mua 2 lần", "Sữa tươi 1L" to "Đã mua 1 lần", "Mứt dâu" to "Thương hiệu bạn ưa thích", "Bánh số 1" to "Nhóm hàng bạn ưa thích", "Bánh số 2" to "Nhóm hàng bạn ưa thích"),
            list.map { it.product.name to it.reason }, "cheapest place, most bought first; no avoided brand, expired price, skipped purchase or listed item")
        assertEquals(Triple("3", Priority.ESSENTIAL, "150000"), Triple(list[0].quantity, list[0].priority, list[0].budget_impact)); assertEquals("OVER_BUDGET", list[0].warnings.single().code)
        assertEquals("1" to Priority.OPTIONAL, list[3].quantity to list[3].priority); assertTrue(list[3].warnings.isEmpty())
        assertEquals(1, send(HttpMethod.Get, "/plans/$id").data().to<PlanView>().items.size, "suggesting adds nothing")
        assertEquals(opened, send(HttpMethod.Get, "/plans/$id/suggestion-runs/${opened.id}").data().to<PlanRun>())
        assertEquals(404, send(HttpMethod.Get, "/plans/$id/optimization-runs/${opened.id}").status.value, "another kind of run")
        assertEquals(404, run(view.plan.version, stranger.tokens.access_token).status.value)

        suspend fun accept(ids: String, version: Int = view.plan.version, access: String = token) = send(HttpMethod.Post, "/plans/$id/suggestion-runs/${opened.id}/accept", """{"expected_version":$version,"suggestion_ids":[$ids]}""", access)
        assertEquals(422, accept("").status.value); assertEquals(422, accept("\"nope\"").status.value); assertEquals(404, accept("\"${list[1].id}\"", access = stranger.tokens.access_token).status.value)
        import(rice, cheaper, milk, beer, old, listed, loved, named("snack1", "Bánh số 1", two, "1500", category = "snack"), *snacks.drop(1).toTypedArray())
        assertEquals(409 to "RESULT_STALE", accept("\"${list[1].id}\",\"${list[3].id}\"").error()); assertEquals(1, send(HttpMethod.Get, "/plans/$id").data().to<PlanView>().items.size, "all or nothing")
        val added = accept("\"${list[1].id}\",\"${list[4].id}\"").data().to<PlanView>()
        assertEquals("67000", added.plan.budget_summary.selected_total); assertEquals(3, added.items.size); assertEquals("2", added.items.single { it.product_id == product(milk).id }.quantity)
        assertEquals(409 to "RESULT_STALE", accept("\"${list[0].id}\"", added.plan.version).error())
    }

    @Test fun nothingToSuggestIsSaidPlainly() = testApplication {
        application { authModule(auth) }
        val rice = named("rice1", "Gạo ST25 5kg", one, "60000"); import(rice); val id = plan(rice)
        assertEquals(422 to "NO_VALID_OPTIONS", send(HttpMethod.Post, "/plans/$id/suggestion-runs", """{"expected_version":3}""").error())
        assertEquals(409 to "VERSION_CONFLICT", send(HttpMethod.Post, "/plans/$id/suggestion-runs", """{"expected_version":1}""").error())
    }
}
