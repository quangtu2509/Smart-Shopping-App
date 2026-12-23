package com.toked.smartshopping.backend

import com.toked.smartshopping.backend.shopping.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.math.BigDecimal
import java.util.UUID
import kotlin.test.*

/** SESSION-01/02/04, HISTORY-01 and TEMPLATE-01 on the isolated PostgreSQL (55432). No route/provider is involved. */
class ShoppingSessionsTest {
    private lateinit var db: Database
    private lateinit var auth: AuthService
    private lateinit var plans: ShoppingPlans
    private lateinit var account: AuthResult
    private lateinit var stranger: AuthResult
    private val token get() = account.tokens.access_token
    private val other get() = stranger.tokens.access_token
    private fun obj(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun key() = UUID.randomUUID().toString()
    private fun failure(code: String, block: () -> Any?): ApiFailure = assertFailsWith<ApiFailure> { block() }.also { assertEquals(code, it.code) }
    private inline fun <reified T> data(result: MutationResult): T = Json.decodeFromJsonElement(result.data)

    @Before fun setup() {
        val url = System.getenv("TEST_DB_URL") ?: "jdbc:postgresql://127.0.0.1:55432/auth00_test"
        require(url == "jdbc:postgresql://127.0.0.1:55432/auth00_test")
        db = Database(url, "auth00_test", ""); db.migrate(); resetAuthTestData(db)
        auth = AuthService(db); plans = auth.shoppingPlans()
        account = auth.register("session-owner@example.com", "Session test password!", "Session test password!", null)
        stranger = auth.register("session-stranger@example.com", "Session test password!", "Session test password!", null)
        seedPlanReferences(db, account.user.id)
    }
    @After fun close() { if (::db.isInitialized) db.close() }

    /** A finalized Plan with one priced item (2 × 15000) and one custom item without a price. */
    private fun finalizedPlan(selections: String = """{"retailer_id":"plan-retailer-a","store_id":null}"""): PlanView {
        val id = data<PlanView>(plans.create(token, key(), obj(
            """{"budget":"500000","currency":"VND","selections":[$selections],"category_ids":["plan-food"]}"""))).plan.id
        val storage = ShoppingData(db, auth)
        fun mutate(block: ShoppingWrite.() -> PlanView) = storage.mutate(token, MutationRequest("POST", "/plans/$id/test", key(), JsonObject(emptyMap()))) {
            MutationResult(200, Json.encodeToJsonElement(block()))
        }
        mutate { catalogState(UUID.fromString(id), 1, CatalogStatus.LOADING) }
        mutate { catalogState(UUID.fromString(id), 2, CatalogStatus.READY) }
        mutate { addItem(UUID.fromString(id), 3, ItemInput("1", custom_name = "Rau tự thêm", unit = "bó")) }
        val product = Product("session-product", "Sữa thử nghiệm", "plan-food", "hộp", "1")
        val offer = Offer(OfferRef(OfferKind.CATALOG, "session-offer"), "v1", product, retailer_id = "plan-retailer-a", price = "15000", currency = "VND",
            source = "FIXTURE", observed_at = "2026-11-01T00:00:00Z", price_scope = PriceScope.RETAILER, freshness = Freshness.FRESH)
        // Fixture row: the offer is no longer in the catalog, so review keeps this stored snapshot.
        db.transaction { c -> execute(c, """INSERT INTO shopping_items(id,plan_id,product_id,offer_kind,offer_id,quantity,quantity_step,unit,priority,product_snapshot,selected_price_snapshot)
            VALUES (?,?,?,'CATALOG',?,?,?,'hộp','ESSENTIAL',?::jsonb,?::jsonb)""", UUID.randomUUID(), UUID.fromString(id), product.id, offer.ref.id,
            BigDecimal("2"), BigDecimal("1"), Json.encodeToString(product), Json.encodeToString(offer)) }
        val review = plans.review(token, id, obj("""{"expected_version":4}"""))
        plans.finalize(token, id, key(), obj("""{"expected_version":4,"review_id":"${review.review_id}","confirm_price_changes":false}"""))
        return plans.get(token, id)
    }
    private fun start(plan: PlanView, access: String = token, requestKey: String = key(), extra: String = "") = plans.startSession(access, plan.plan.id, requestKey,
        obj("""{"expected_version":${plan.plan.version},"plan_revision":${plan.plan.revision}$extra}"""))
    private fun outcome(session: SessionView, itemId: String, status: String, version: Int = session.version, access: String = token) =
        data<SessionView>(plans.itemOutcome(access, session.id, itemId, key(), obj("""{"expected_version":$version,"status":"$status"}""")))

    @Test fun sessionChecklistCompletionHistoryAndTemplateRules() {
        val plan = finalizedPlan()
        failure("RESOURCE_NOT_FOUND") { start(plan, other) }
        failure("INVALID_STATE") { plans.startSession(token, plan.plan.id, key(), obj("""{"expected_version":${plan.plan.version},"plan_revision":9}""")) }
        failure("VERSION_CONFLICT") { plans.startSession(token, plan.plan.id, key(), obj("""{"expected_version":1,"plan_revision":1}""")) }
        failure("RESOURCE_NOT_FOUND") { start(plan, extra = ""","route_id":"${UUID.randomUUID()}"""") }

        val started = start(plan, requestKey = "start-once"); var session = data<SessionView>(started)
        assertEquals(201, started.status); assertEquals("/api/v1/shopping-sessions/${session.id}", started.location)
        assertEquals(1, session.version); assertEquals("IN_PROGRESS", session.status); assertNull(session.active_route); assertNull(session.history_id)
        assertTrue(session.items.all { it.status == ItemOutcome.PENDING && it.origin == ItemOrigin.INITIAL_PLAN })
        val priced = session.items.single { it.product_id == "session-product" }; val custom = session.items.single { it.custom_name == "Rau tự thêm" }
        assertEquals("Sữa thử nghiệm", priced.product_snapshot?.name); assertEquals("plan-retailer-a", priced.retailer_id); assertEquals("plan-food", priced.category_id)
        assertEquals("30000", session.active_budget.selected_total); assertFalse(session.active_budget.is_complete)
        assertEquals(listOf(custom.id), session.active_budget.missing_price_item_ids)
        assertEquals("0", session.purchased_total); assertTrue(session.purchased_total_complete)
        // The finalized revision stays current while shopping; the Plan itself is no longer editable.
        val running = plans.get(token, plan.plan.id)
        assertEquals(PlanStatus.IN_PROGRESS, running.plan.status); assertEquals(1, running.current_finalized_revision); assertEquals(plan.plan.version + 1, running.plan.version)
        failure("INVALID_STATE") { plans.reopen(token, plan.plan.id, key(), obj("""{"expected_version":${running.plan.version}}""")) }
        assertEquals(started, start(plan, requestKey = "start-once"))
        assertEquals(session.id, failure("INVALID_STATE") { start(running) }.details["session_id"]?.jsonPrimitive?.content)
        assertEquals(session, plans.session(token, session.id))
        failure("RESOURCE_NOT_FOUND") { plans.session(other, session.id) }

        session = outcome(session, priced.id, "PURCHASED")
        assertEquals(2, session.version); assertEquals("30000", session.purchased_total); assertTrue(session.purchased_total_complete)
        assertEquals(2, outcome(session, priced.id, "PURCHASED").version, "same outcome is a no-op")
        failure("VERSION_CONFLICT") { outcome(session, custom.id, "PURCHASED", version = 1) }
        failure("INVALID_STATE") { outcome(session, priced.id, "REMOVED_BY_USER") }
        failure("VALIDATION_ERROR") { outcome(session, custom.id, "REPLACED") }
        failure("RESOURCE_NOT_FOUND") { outcome(session, custom.id, "PURCHASED", access = other) }
        failure("RESOURCE_NOT_FOUND") { outcome(session, UUID.randomUUID().toString(), "PURCHASED") }
        session = outcome(session, custom.id, "REMOVED_BY_USER")
        assertTrue(session.active_budget.is_complete, "a removed item no longer counts as a missing price")
        session = outcome(session, custom.id, "PENDING"); assertEquals(4, session.version)
        // A purchased item without a price makes the purchased total incomplete, never 0.
        session = outcome(session, custom.id, "PURCHASED")
        assertFalse(session.purchased_total_complete); assertEquals(listOf(custom.id), session.missing_purchased_price_item_ids); assertEquals("30000", session.purchased_total)
        session = outcome(session, custom.id, "PENDING")

        fun complete(ids: String, requestKey: String = key(), version: Int = session.version) = plans.completeSession(token, session.id, requestKey,
            obj("""{"expected_version":$version,"confirmed_skip_pending_ids":$ids}"""))
        val unconfirmed = failure("PENDING_ITEMS_REQUIRE_CONFIRMATION") { complete("[]") }
        assertEquals(listOf(custom.id), unconfirmed.details["pending_item_ids"]!!.jsonArray.map { it.jsonPrimitive.content })
        failure("PENDING_ITEMS_REQUIRE_CONFIRMATION") { complete("""["${custom.id}","${priced.id}"]""") }
        failure("RESOURCE_NOT_FOUND") { plans.completeSession(other, session.id, key(), obj("""{"expected_version":${session.version},"confirmed_skip_pending_ids":[]}""")) }
        val completed = complete("""["${custom.id}"]""", "complete-once"); val result = data<CompletionResult>(completed)
        val history = result.history
        assertEquals("COMPLETED", result.session.status); assertEquals(history.id, result.session.history_id)
        assertEquals("30000", history.final_purchased_total); assertTrue(history.is_complete); assertEquals("VND", history.currency)
        assertEquals(ItemOutcome.PURCHASED, history.final_items.single { it.id == priced.id }.status)
        assertEquals(ItemOutcome.SKIPPED_AT_COMPLETION, history.final_items.single { it.id == custom.id }.status)
        assertTrue(history.initial_items.all { it.status == ItemOutcome.PENDING }); assertEquals(1, history.plan_revision)
        assertEquals(PlanStatus.COMPLETED, plans.get(token, plan.plan.id).plan.status)
        assertEquals(completed, complete("""["${custom.id}"]""", "complete-once"))
        assertEquals(history.id, failure("INVALID_STATE") { complete("[]", version = result.session.version) }.details["history_id"]?.jsonPrimitive?.content)
        failure("INVALID_STATE") { outcome(result.session, priced.id, "PENDING") }
        db.transaction { c -> query(c, "SELECT count(*) FROM shopping_history").use { s -> s.executeQuery().use { r -> r.next(); assertEquals(1, r.getInt(1)) } } }

        assertEquals(listOf(history), plans.histories(token, null, null, 20, null).items)
        assertEquals(history, plans.history(token, history.id))
        assertTrue(plans.histories(other, null, null, 20, null).items.isEmpty())
        failure("RESOURCE_NOT_FOUND") { plans.history(other, history.id) }
        assertTrue(plans.histories(token, "2999-01-01T00:00:00Z", null, 20, null).items.isEmpty())
        assertEquals(1, plans.histories(token, "2000-01-01T00:00:00Z", "2999-01-01T00:00:00Z", 20, null).items.size)
        failure("VALIDATION_ERROR") { plans.histories(token, "yesterday", null, 20, null) }

        fun template(body: String, access: String = token, requestKey: String = key()) = plans.createTemplate(access, requestKey, obj(body))
        val saved = template("""{"name":"  Đi chợ tuần  ","source_history_id":"${history.id}"}""", requestKey = "template-once"); val fromHistory = data<Template>(saved)
        assertEquals(201, saved.status); assertEquals("/api/v1/templates/${fromHistory.id}", saved.location)
        assertEquals("Đi chợ tuần", fromHistory.name); assertEquals(history.id, fromHistory.source_history_id); assertNull(fromHistory.source_plan_id)
        val copied = fromHistory.items.single()
        assertEquals(listOf("session-product", "Sữa thử nghiệm", "2", "hộp"), listOf(copied.product_id, copied.name, copied.quantity, copied.unit))
        assertEquals(Priority.ESSENTIAL, copied.priority)
        assertFalse("price" in Json.encodeToString(fromHistory), "a template never carries a price")
        assertEquals(saved, template("""{"name":"  Đi chợ tuần  ","source_history_id":"${history.id}"}""", requestKey = "template-once"))
        val fromPlan = data<Template>(template("""{"name":"Từ kế hoạch","source_plan_id":"${plan.plan.id}"}"""))
        assertEquals(2, fromPlan.items.size)
        failure("VALIDATION_ERROR") { template("""{"name":"Hai nguồn","source_plan_id":"${plan.plan.id}","source_history_id":"${history.id}"}""") }
        failure("VALIDATION_ERROR") { template("""{"name":"Không nguồn"}""") }
        failure("VALIDATION_ERROR") { template("""{"name":"   ","source_history_id":"${history.id}"}""") }
        failure("UNKNOWN_FIELD") { template("""{"name":"x","source_history_id":"${history.id}","owner_id":"${stranger.user.id}"}""") }
        failure("RESOURCE_NOT_FOUND") { template("""{"name":"Của người khác","source_plan_id":"${plan.plan.id}"}""", other) }
        failure("RESOURCE_NOT_FOUND") { template("""{"name":"Của người khác","source_history_id":"${history.id}"}""", other) }
        assertEquals(listOf(fromPlan.id, fromHistory.id), plans.templates(token, null, 20, null).items.map { it.id })
        val first = plans.templates(token, null, 1, null); assertNotNull(first.next_cursor)
        assertEquals(listOf(fromHistory.id), plans.templates(token, null, 1, first.next_cursor).items.map { it.id })
        assertEquals(listOf(fromHistory.id), plans.templates(token, "chợ", 20, null).items.map { it.id })
        assertTrue(plans.templates(other, null, 20, null).items.isEmpty())
        failure("RESOURCE_NOT_FOUND") { plans.template(other, fromHistory.id) }
        failure("VERSION_CONFLICT") { plans.deleteTemplate(token, fromHistory.id, key(), "7") }
        failure("RESOURCE_NOT_FOUND") { plans.deleteTemplate(other, fromHistory.id, key(), "1") }
        assertEquals(204, plans.deleteTemplate(token, fromHistory.id, key(), "1").status)
        failure("RESOURCE_NOT_FOUND") { plans.template(token, fromHistory.id) }
        assertEquals(history, plans.history(token, history.id), "deleting a template keeps its source")
    }

    @Test fun deletingAFinalizedOrCompletedPlanHidesItAndKeepsSessionHistoryAndTemplates() {
        fun delete(plan: PlanView, version: Int = plan.plan.version, access: String = token) = plans.delete(access, plan.plan.id, key(), "$version")
        val shopped = finalizedPlan(); val session = data<SessionView>(start(shopped))
        failure("INVALID_STATE") { delete(plans.get(token, shopped.plan.id)) }
        val skipped = Json.encodeToString(session.items.map { it.id })
        val history = data<CompletionResult>(plans.completeSession(token, session.id, key(),
            obj("""{"expected_version":${session.version},"confirmed_skip_pending_ids":$skipped}"""))).history
        val template = data<Template>(plans.createTemplate(token, key(), obj("""{"name":"Từ kế hoạch","source_plan_id":"${shopped.plan.id}"}""")))
        val done = plans.get(token, shopped.plan.id); val finalized = finalizedPlan()
        val reopened = finalizedPlan().let { data<PlanView>(plans.reopen(token, it.plan.id, key(), obj("""{"expected_version":${it.plan.version}}"""))) }
        assertEquals(1, reopened.plan.revision)

        failure("RESOURCE_NOT_FOUND") { delete(done, access = other) }
        failure("VERSION_CONFLICT") { delete(done, version = 1) }
        assertEquals(204, delete(done).status)
        assertEquals(setOf(finalized.plan.id, reopened.plan.id), plans.list(token, null, 20, null).items.map { it.id }.toSet())
        failure("RESOURCE_NOT_FOUND") { plans.get(token, done.plan.id) }
        failure("RESOURCE_NOT_FOUND") { delete(done) }
        for (plan in listOf(finalized, reopened)) assertEquals(204, delete(plan).status)
        failure("RESOURCE_NOT_FOUND") { start(finalized) }
        assertTrue(plans.list(token, null, 20, null).items.isEmpty())

        assertEquals(listOf(history), plans.histories(token, null, null, 20, null).items); assertEquals(history, plans.history(token, history.id))
        assertEquals("COMPLETED", plans.session(token, session.id).status); assertEquals(template, plans.template(token, template.id))
        db.transaction { c -> query(c, "SELECT (SELECT count(*) FROM shopping_plan_revisions),(SELECT count(*) FROM shopping_audit WHERE action='PLAN_DELETED')").use { s ->
            s.executeQuery().use { r -> r.next(); assertEquals(3, r.getInt(1)); assertEquals(3, r.getInt(2)) } } }
    }

    @Test fun completingWithNothingPendingNeedsNoSkipConfirmation() {
        val plan = finalizedPlan(); var session = data<SessionView>(start(plan))
        session.items.forEach { session = outcome(session, it.id, if (it.product_id != null) "PURCHASED" else "REMOVED_BY_USER") }
        val history = data<CompletionResult>(plans.completeSession(token, session.id, key(), obj("""{"expected_version":${session.version},"confirmed_skip_pending_ids":[]}"""))).history
        assertEquals(setOf(ItemOutcome.PURCHASED, ItemOutcome.REMOVED_BY_USER), history.final_items.map { it.status }.toSet())
        assertEquals("30000", history.final_purchased_total)
    }

    /** ROUTE-01 over HTTP with a fake map provider: failed run → manual point → READY route → ACTIVE in the Session → COMPLETED. */
    @Test fun routeRunAttachesToSessionAndKeepsTheChecklistWhenNoBranchIsFound() = testApplication {
        val found = mutableListOf<com.toked.smartshopping.backend.map.Place>()
        val map = object : com.toked.smartshopping.backend.map.MapProvider {
            override suspend fun geocode(query: String, bias: Coordinate?) = emptyList<com.toked.smartshopping.backend.map.Address>()
            override suspend fun reverseGeocode(point: Coordinate): com.toked.smartshopping.backend.map.Address? = null
            override suspend fun places(name: String, center: Coordinate, radiusMeters: Int, limit: Int) = found.toList().also { assertEquals("Cửa hàng thử nghiệm A", name) }
            override suspend fun matrix(sources: List<Coordinate>, targets: List<Coordinate>, mode: String) =
                sources.map { targets.map { com.toked.smartshopping.backend.map.Leg(500.0, 90.0) } }
            override suspend fun route(waypoints: List<Coordinate>, mode: String) = com.toked.smartshopping.backend.map.RouteLine(
                listOf(com.toked.smartshopping.backend.map.Leg(500.0, 90.0)), waypoints.map { listOf(it.longitude, it.latitude) }, 500.0, 90.0)
        }
        application { authModule(auth, map = map) }
        val plan = finalizedPlan(); val id = plan.plan.id
        suspend fun send(method: HttpMethod, path: String, body: String? = null, access: String = token, requestKey: String? = key()) = client.request("/api/v1$path") {
            this.method = method; bearerAuth(access); requestKey?.let { header("Idempotency-Key", it) }
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
        }
        suspend fun data(response: HttpResponse) = obj(response.bodyAsText()).getValue("data").jsonObject
        fun route(extra: String = "") = """{"expected_version":${plan.plan.version},"plan_revision":1,"start_location":{"latitude":10.776,"longitude":106.7}$extra}"""

        assertEquals(HttpStatusCode.BadRequest, send(HttpMethod.Post, "/plans/$id/route-runs", route(), requestKey = null).status)
        assertEquals(HttpStatusCode.UnprocessableEntity, send(HttpMethod.Post, "/plans/$id/route-runs",
            """{"expected_version":${plan.plan.version},"plan_revision":1,"start_location":{"latitude":91,"longitude":106.7}}""").status)
        assertEquals(HttpStatusCode.UnprocessableEntity, send(HttpMethod.Post, "/plans/$id/route-runs", route(""","travel_mode":"drive"""")).status, "no silent car fallback")
        assertEquals(HttpStatusCode.NotFound, send(HttpMethod.Post, "/plans/$id/route-runs", route(), access = other).status)

        // No branch near the start: the run fails, names the retailer, and the Session can still start without a route.
        val failed = send(HttpMethod.Post, "/plans/$id/route-runs", route())
        assertEquals(HttpStatusCode.Accepted, failed.status)
        val failedRun = data(failed)
        assertEquals("FAILED", failedRun.getValue("status").jsonPrimitive.content)
        assertEquals("NO_STORE_FOUND", failedRun.getValue("error").jsonObject.getValue("code").jsonPrimitive.content)
        assertEquals(listOf("plan-retailer-a"), failedRun.getValue("missing_retailer_ids").jsonArray.map { it.jsonPrimitive.content })
        assertEquals(HttpStatusCode.Conflict, send(HttpMethod.Post, "/plans/$id/shopping-sessions",
            """{"expected_version":${plan.plan.version},"plan_revision":1,"route_id":"${failedRun.getValue("id").jsonPrimitive.content}"}""").status)
        assertEquals(HttpStatusCode.UnprocessableEntity, send(HttpMethod.Post, "/plans/$id/route-runs",
            route(""","manual_stops":[{"retailer_id":"plan-retailer-b","location":{"latitude":10.78,"longitude":106.71}}]""")).status, "only the Plan's own retailers")

        // Candidates: read-only, nearest branches per retailer of the finalized Plan; only 10 km or the wider 25 km search.
        suspend fun candidates(query: String, access: String = token) = send(HttpMethod.Get, "/plans/$id/route-candidates?$query", access = access, requestKey = null)
        assertEquals(HttpStatusCode.UnprocessableEntity, candidates("latitude=10.7&longitude=106.7&radius_m=5000").status)
        assertEquals(HttpStatusCode.UnprocessableEntity, candidates("latitude=x&longitude=106.7").status)
        assertEquals(HttpStatusCode.BadRequest, candidates("latitude=10.7&longitude=106.7&owner=x").status)
        assertEquals(HttpStatusCode.NotFound, candidates("latitude=10.7&longitude=106.7", other).status)
        found += com.toked.smartshopping.backend.map.Place("p-a", "Chi nhánh A gần", "1 Đường A", Coordinate(10.78, 106.71), 420.0)
        val listed = data(candidates("latitude=10.776&longitude=106.7&radius_m=25000"))
        assertEquals(25000, listed.getValue("radius_meters").jsonPrimitive.int)
        val retailer = listed.getValue("retailers").jsonArray.single().jsonObject
        assertEquals("plan-retailer-a", retailer.getValue("retailer_id").jsonPrimitive.content)
        val candidate = retailer.getValue("candidates").jsonArray.single().jsonObject
        assertEquals("p-a", candidate.getValue("place_id").jsonPrimitive.content); assertEquals(420.0, candidate.getValue("distance_meters").jsonPrimitive.double)

        // A branch picked from the candidates keeps its provider identity; skipping every retailer leaves no stop.
        val picked = data(send(HttpMethod.Post, "/plans/$id/route-runs", route(""","manual_stops":[{"retailer_id":"plan-retailer-a","place_id":"p-a",
            "name":"Chi nhánh A gần","address":"1 Đường A","location":{"latitude":10.78,"longitude":106.71}}]""")))
        val pickedStop = picked.getValue("result").jsonObject.getValue("stops").jsonArray.single().jsonObject
        assertEquals("GEOAPIFY:p-a", pickedStop.getValue("source").jsonPrimitive.content); assertEquals("Chi nhánh A gần", pickedStop.getValue("name").jsonPrimitive.content)
        assertEquals(HttpStatusCode.UnprocessableEntity, send(HttpMethod.Post, "/plans/$id/route-runs", route(""","skipped_retailer_ids":["plan-retailer-a"]""")).status)
        assertEquals(HttpStatusCode.UnprocessableEntity, send(HttpMethod.Post, "/plans/$id/route-runs", route(""","skipped_retailer_ids":["plan-retailer-a"],
            "manual_stops":[{"retailer_id":"plan-retailer-a","location":{"latitude":10.78,"longitude":106.71}}]""")).status, "chosen and skipped at once")

        // The User places the store; the route uses that point as is.
        val manual = send(HttpMethod.Post, "/plans/$id/route-runs", route(""","manual_stops":[{"retailer_id":"plan-retailer-a","location":{"latitude":10.78,"longitude":106.71}}]"""))
        val run = data(manual); val runId = run.getValue("id").jsonPrimitive.content
        assertEquals("/api/v1/plans/$id/route-runs/$runId", manual.headers[HttpHeaders.Location])
        assertEquals("SUCCEEDED", run.getValue("status").jsonPrimitive.content)
        val result = run.getValue("result").jsonObject
        assertEquals("READY", result.getValue("status").jsonPrimitive.content)
        assertEquals("motorcycle", result.getValue("travel_mode").jsonPrimitive.content)
        assertEquals("MANUAL", result.getValue("stops").jsonArray.single().jsonObject.getValue("source").jsonPrimitive.content)
        assertTrue(result.getValue("attribution").jsonArray.any { it.jsonObject.getValue("text").jsonPrimitive.content.contains("OpenStreetMap") })
        assertEquals(run, data(send(HttpMethod.Get, "/plans/$id/route-runs/$runId")))
        assertEquals(HttpStatusCode.NotFound, send(HttpMethod.Get, "/plans/$id/route-runs/$runId", access = other).status)

        val session = data(send(HttpMethod.Post, "/plans/$id/shopping-sessions", """{"expected_version":${plan.plan.version},"plan_revision":1,"route_id":"$runId"}"""))
        val active = session.getValue("active_route").jsonObject
        assertEquals("ACTIVE", active.getValue("status").jsonPrimitive.content); assertEquals(runId, active.getValue("id").jsonPrimitive.content)
        assertEquals(2, session.getValue("items").jsonArray.size, "the custom item stays in the checklist even though it has no stop")
        val sessionId = session.getValue("id").jsonPrimitive.content
        val pending = session.getValue("items").jsonArray.map { "\"${it.jsonObject.getValue("id").jsonPrimitive.content}\"" }
        assertEquals(HttpStatusCode.OK, send(HttpMethod.Post, "/shopping-sessions/$sessionId/complete", """{"expected_version":1,"confirmed_skip_pending_ids":$pending}""").status)
        assertEquals("COMPLETED", data(send(HttpMethod.Get, "/plans/$id/route-runs/$runId")).getValue("result").jsonObject.getValue("status").jsonPrimitive.content)
    }

    private fun catalogOffer(retailer: String, price: String): Offer {
        val product = Product("change-$retailer", "Món mới $retailer", "plan-food", "hộp", "1")
        val offer = Offer(OfferRef(OfferKind.CATALOG, "change-offer-$retailer"), "v1", product, retailer_id = retailer, price = price, currency = "VND",
            source = "FIXTURE", observed_at = "2026-11-01T00:00:00Z", price_scope = PriceScope.RETAILER, freshness = Freshness.FRESH)
        db.transaction { c ->
            execute(c, "INSERT INTO shopping_products(id,category_id,payload) VALUES (?,?,?::jsonb)", product.id, product.category_id, Json.encodeToString(product))
            execute(c, "INSERT INTO shopping_offers(kind,id,product_id,retailer_id,currency,payload) VALUES ('CATALOG',?,?,?,'VND',?::jsonb)", offer.ref.id, product.id, retailer, shoppingJson.encodeToString(offer))
        }
        return offer
    }
    /** SESSION-03 without a route: propose, reject, expire, confirm. Proposals never touch the Session; confirming is one version step. */
    @Test fun addingAndReplacingItemsWhileShoppingKeepsTheOldItemAndItsLink() {
        val plan = finalizedPlan(); var session = data<SessionView>(start(plan)); val offer = catalogOffer("plan-retailer-a", "600000"); val foreign = catalogOffer("plan-retailer-b", "1000")
        val priced = session.items.single { it.product_id != null }; val custom = session.items.single { it.product_id == null }
        fun propose(extra: String, o: Offer = offer, version: Int = session.version, quantity: String = "1", access: String = token) = data<ItemChangeProposal>(plans.createItemProposal(access, session.id, key(),
            obj("""{"expected_version":$version,"offer_ref":{"kind":"CATALOG","id":"${o.ref.id}"},"expected_offer_version":"${o.version}","quantity":"$quantity",$extra}""")))
        fun confirm(proposal: ItemChangeProposal, requestKey: String = key(), version: Int = session.version) = plans.confirmItemProposal(token, session.id, proposal.id, requestKey,
            obj("""{"expected_version":$version,"accept_route_change":false}"""))
        val add = """"kind":"ADD""""; val replace = """"kind":"REPLACE","item_id":"${priced.id}""""
        failure("RESOURCE_NOT_FOUND") { propose(add, access = other) }
        failure("VERSION_CONFLICT") { propose(add, version = 9) }
        failure("VALIDATION_ERROR") { propose(add, foreign) }
        failure("VALIDATION_ERROR") { propose(add, quantity = "0") }
        failure("VALIDATION_ERROR") { propose(""""kind":"REPLACE"""") }
        failure("VALIDATION_ERROR") { propose("""$add,"item_id":"${priced.id}"""") }
        failure("PRICE_CHANGED") { propose(add, offer.copy(version = "v0")) }

        val rejected = propose(add)
        assertEquals(Priority.RECOMMENDED, rejected.priority); assertFalse(rejected.route_recalculation_required); assertEquals(listOf("OVER_BUDGET"), rejected.warnings.map { it.code })
        assertEquals(rejected, plans.itemProposal(token, session.id, rejected.id))
        failure("RESOURCE_NOT_FOUND") { plans.itemProposal(other, session.id, rejected.id) }
        assertEquals(204, plans.rejectItemProposal(token, session.id, rejected.id, key(), "1").status)
        assertEquals(session, plans.session(token, session.id), "a rejected proposal changes nothing")
        failure("RESOURCE_NOT_FOUND") { confirm(rejected) }

        val superseded = propose(add); val first = propose(add)
        failure("RESOURCE_NOT_FOUND") { confirm(superseded) }
        val confirmed = confirm(first, "confirm-once"); session = data(confirmed)
        assertEquals(confirmed, confirm(first, "confirm-once", version = 1), "a retry never adds the item twice")
        val added = session.items.single { it.origin == ItemOrigin.ADDED_DURING_SHOPPING }
        assertEquals(2, session.version); assertEquals(ItemOutcome.PENDING, added.status); assertEquals("600000", added.selected_price_snapshot?.price); assertNull(added.replaces_session_item_id)
        assertEquals("130000", session.active_budget.over_budget_amount, "over budget warns but never blocks")

        // The Session moved on after this proposal, so it can no longer be confirmed.
        val stale = propose(replace); session = outcome(session, custom.id, "PURCHASED")
        failure("PROPOSAL_EXPIRED") { confirm(stale) }
        failure("INVALID_STATE") { propose(""""kind":"REPLACE","item_id":"${custom.id}"""") }
        val late = propose(replace)
        db.transaction { c -> execute(c, "UPDATE shopping_item_proposals SET payload=jsonb_set(payload,'{expires_at}','\"2026-01-01T00:00:00Z\"')") }
        failure("PROPOSAL_EXPIRED") { confirm(late) }
        val change = propose(replace, quantity = "3"); assertEquals(Priority.ESSENTIAL, change.priority, "a replacement keeps the old priority")
        session = data(confirm(change))
        val new = session.items.single { it.origin == ItemOrigin.REPLACEMENT }
        assertEquals(ItemOutcome.REPLACED, session.items.single { it.id == priced.id }.status); assertEquals(priced.id, new.replaces_session_item_id)
        assertEquals("2400000", session.active_budget.selected_total, "the replaced item no longer counts")
        failure("INVALID_STATE") { outcome(session, priced.id, "PENDING") }
        val history = data<CompletionResult>(plans.completeSession(token, session.id, key(),
            obj("""{"expected_version":${session.version},"confirmed_skip_pending_ids":["${added.id}","${new.id}"]}"""))).history
        assertEquals(2, history.initial_items.size); assertEquals(4, history.final_items.size); assertEquals(ItemOutcome.REPLACED, history.final_items.single { it.id == priced.id }.status)
    }
    /** ROUTE-02: a place outside the active route needs a reviewed route; item and route then change together. */
    @Test fun itemFromAPlaceOutsideTheRouteNeedsAnAcceptedRoute() = testApplication {
        val found = mutableListOf<com.toked.smartshopping.backend.map.Place>()
        val map = object : com.toked.smartshopping.backend.map.MapProvider {
            override suspend fun geocode(query: String, bias: Coordinate?) = emptyList<com.toked.smartshopping.backend.map.Address>()
            override suspend fun reverseGeocode(point: Coordinate): com.toked.smartshopping.backend.map.Address? = null
            override suspend fun places(name: String, center: Coordinate, radiusMeters: Int, limit: Int) = found.toList()
            override suspend fun matrix(sources: List<Coordinate>, targets: List<Coordinate>, mode: String) = sources.map { targets.map { com.toked.smartshopping.backend.map.Leg(500.0, 90.0) } }
            override suspend fun route(waypoints: List<Coordinate>, mode: String) = (waypoints.size - 1).let { legs -> com.toked.smartshopping.backend.map.RouteLine(
                List(legs) { com.toked.smartshopping.backend.map.Leg(500.0, 90.0) }, waypoints.map { listOf(it.longitude, it.latitude) }, 500.0 * legs, 90.0 * legs) }
        }
        application { authModule(auth, map = map) }
        val plan = finalizedPlan("""{"retailer_id":"plan-retailer-a"},{"retailer_id":"plan-retailer-b"}"""); val offer = catalogOffer("plan-retailer-b", "20000")
        suspend fun send(method: HttpMethod, path: String, body: String? = null) = client.request("/api/v1$path") {
            this.method = method; bearerAuth(token); header("Idempotency-Key", key())
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
        }
        suspend fun data(response: HttpResponse) = obj(response.bodyAsText()).getValue("data")
        suspend fun code(response: HttpResponse) = obj(response.bodyAsText()).getValue("error").jsonObject.getValue("code").jsonPrimitive.content
        val start = """"start_location":{"latitude":10.776,"longitude":106.7}"""
        val route = Json.decodeFromJsonElement<RouteRun>(data(send(HttpMethod.Post, "/plans/${plan.plan.id}/route-runs",
            """{"expected_version":${plan.plan.version},"plan_revision":1,$start,"manual_stops":[{"retailer_id":"plan-retailer-a","location":{"latitude":10.78,"longitude":106.71}}]}""")))
        val session = data<SessionView>(start(plan, extra = ""","route_id":"${route.id}""""))
        val base = "/shopping-sessions/${session.id}"
        suspend fun propose(extra: String) = Json.decodeFromJsonElement<ItemChangeProposal>(data(send(HttpMethod.Post, "$base/item-change-proposals",
            """{"expected_version":1,"offer_ref":{"kind":"CATALOG","id":"${offer.ref.id}"},"expected_offer_version":"v1","quantity":"1",$extra}""").also { assertEquals(HttpStatusCode.Created, it.status) }))
        suspend fun reroute(p: ItemChangeProposal) = send(HttpMethod.Post, "$base/route-update-proposals", """{"expected_version":1,"item_change_proposal_id":"${p.id}",$start}""")
        suspend fun confirm(p: ItemChangeProposal, extra: String) = send(HttpMethod.Post, "$base/item-change-proposals/${p.id}/confirm", """{"expected_version":1,$extra}""")

        val add = propose(""""kind":"ADD""""); assertTrue(add.route_recalculation_required)
        val failed = Json.decodeFromJsonElement<RouteUpdateProposal>(data(reroute(add)))
        assertEquals("FAILED", failed.status); assertEquals("NO_STORE_FOUND", failed.error?.code); assertNull(failed.proposed_route)
        assertEquals("ROUTE_CONFIRMATION_REQUIRED", code(confirm(add, """"accept_route_change":true,"route_proposal_id":"${failed.id}"""")))
        found += com.toked.smartshopping.backend.map.Place("p-b", "Chi nhánh B", "1 Đường B", Coordinate(10.79, 106.72), 900.0)
        val response = reroute(add); assertEquals(HttpStatusCode.Accepted, response.status)
        val ready = Json.decodeFromJsonElement<RouteUpdateProposal>(data(response))
        assertEquals("READY", ready.status); assertEquals(setOf("plan-retailer-a", "plan-retailer-b"), ready.proposed_route!!.stops.map { it.retailer_id }.toSet())
        assertEquals(500.0, ready.distance_delta_meters); assertEquals(90.0, ready.duration_delta_seconds)
        assertEquals(ready, Json.decodeFromJsonElement(data(send(HttpMethod.Get, "$base/route-update-proposals/${ready.id}"))))
        assertEquals("ROUTE_CONFIRMATION_REQUIRED", code(confirm(add, """"accept_route_change":false""")))
        assertEquals(session, plans.session(token, session.id), "proposals leave the items and the active route alone")
        assertEquals(HttpStatusCode.NoContent, send(HttpMethod.Delete, "$base/item-change-proposals/${add.id}?expected_version=1").status)
        assertEquals(HttpStatusCode.NotFound, send(HttpMethod.Get, "$base/route-update-proposals/${ready.id}").status)

        // Replacing the only item bought at A: nothing is left there, so the new route goes to B only.
        val replace = propose(""""kind":"REPLACE","item_id":"${session.items.single { it.product_id != null }.id}"""")
        val only = Json.decodeFromJsonElement<RouteUpdateProposal>(data(reroute(replace)))
        assertEquals(listOf("plan-retailer-b"), only.proposed_route!!.stops.map { it.retailer_id }); assertEquals(0.0, only.distance_delta_meters)
        val done = Json.decodeFromJsonElement<SessionView>(data(confirm(replace, """"accept_route_change":true,"route_proposal_id":"${only.id}"""").also { assertEquals(HttpStatusCode.OK, it.status) }))
        assertEquals(2, done.version); assertEquals(only.proposed_route!!.id, done.active_route!!.getValue("id").jsonPrimitive.content)
        assertEquals("ACTIVE", done.active_route!!.getValue("status").jsonPrimitive.content)
        assertEquals("INVALIDATED", plans.routeRun(token, plan.plan.id, route.id).status)
        assertEquals("plan-retailer-b", done.items.single { it.origin == ItemOrigin.REPLACEMENT }.retailer_id)
    }

    @Test fun routeWithoutGeoapifyKeyIsUnavailableNotFake() = testApplication {
        application { authModule(auth) }
        val plan = finalizedPlan()
        val response = client.post("/api/v1/plans/${plan.plan.id}/route-runs") {
            bearerAuth(token); header("Idempotency-Key", key()); contentType(ContentType.Application.Json)
            setBody("""{"expected_version":${plan.plan.version},"plan_revision":1,"start_location":{"latitude":10.7,"longitude":106.7}}""")
        }
        assertEquals(HttpStatusCode.ServiceUnavailable, response.status)
        assertTrue(response.bodyAsText().contains("MAP_PROVIDER_UNCONFIGURED"))
    }

    @Test fun httpContractFromStartToTemplate() = testApplication {
        application { authModule(auth) }
        val plan = finalizedPlan()
        for (path in listOf("/histories", "/templates", "/shopping-sessions/${UUID.randomUUID()}")) assertEquals(HttpStatusCode.Unauthorized, client.get("/api/v1$path").status)
        suspend fun send(method: HttpMethod, path: String, body: String? = null) = client.request("/api/v1$path") {
            this.method = method; bearerAuth(token); header("Idempotency-Key", key())
            if (body != null) { contentType(ContentType.Application.Json); setBody(body) }
        }
        suspend fun data(response: HttpResponse) = obj(response.bodyAsText()).getValue("data").jsonObject
        fun text(json: JsonObject, field: String) = json.getValue(field).jsonPrimitive.content
        val started = send(HttpMethod.Post, "/plans/${plan.plan.id}/shopping-sessions", """{"expected_version":${plan.plan.version},"plan_revision":1}""")
        assertEquals(HttpStatusCode.Created, started.status)
        var session = data(started); val sessionId = text(session, "id")
        assertEquals("/api/v1/shopping-sessions/$sessionId", started.headers[HttpHeaders.Location])
        val again = send(HttpMethod.Post, "/plans/${plan.plan.id}/shopping-sessions", """{"expected_version":${plan.plan.version},"plan_revision":1}""")
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertEquals(sessionId, obj(again.bodyAsText()).getValue("error").jsonObject.getValue("details").jsonObject.getValue("session_id").jsonPrimitive.content)
        assertEquals(session, data(send(HttpMethod.Get, "/shopping-sessions/$sessionId")))
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/shopping-sessions/$sessionId") { bearerAuth(other) }.status)
        val items = session.getValue("items").jsonArray.map { text(it.jsonObject, "id") }
        session = data(send(HttpMethod.Patch, "/shopping-sessions/$sessionId/items/${items[0]}/outcome", """{"expected_version":1,"status":"PURCHASED"}"""))
        assertEquals(HttpStatusCode.BadRequest, send(HttpMethod.Patch, "/shopping-sessions/$sessionId/items/${items[0]}/outcome",
            """{"expected_version":2,"status":"PENDING","actual_price":"1"}""").status, "the checklist never accepts a price")
        assertEquals(HttpStatusCode.Conflict, send(HttpMethod.Post, "/shopping-sessions/$sessionId/complete", """{"expected_version":2,"confirmed_skip_pending_ids":[]}""").status)
        val completed = send(HttpMethod.Post, "/shopping-sessions/$sessionId/complete", """{"expected_version":2,"confirmed_skip_pending_ids":["${items[1]}"]}""")
        assertEquals(HttpStatusCode.OK, completed.status)
        val historyId = text(data(completed).getValue("history").jsonObject, "id")
        assertEquals(historyId, text(data(send(HttpMethod.Get, "/histories?limit=1")).getValue("items").jsonArray.single().jsonObject, "id"))
        assertEquals(HttpStatusCode.OK, send(HttpMethod.Get, "/histories/$historyId").status)
        assertEquals(HttpStatusCode.BadRequest, send(HttpMethod.Get, "/histories?owner_id=x").status)
        val template = send(HttpMethod.Post, "/templates", """{"name":"Mẫu HTTP","source_plan_id":"${plan.plan.id}"}""")
        assertEquals(HttpStatusCode.Created, template.status)
        val templateId = text(data(template), "id")
        assertEquals("/api/v1/templates/$templateId", template.headers[HttpHeaders.Location])
        assertEquals(1, data(send(HttpMethod.Get, "/templates?q=http")).getValue("items").jsonArray.size)
        assertEquals(HttpStatusCode.OK, send(HttpMethod.Get, "/templates/$templateId").status)
        assertEquals(HttpStatusCode.NoContent, send(HttpMethod.Delete, "/templates/$templateId?expected_version=1").status)
        assertEquals(HttpStatusCode.NotFound, send(HttpMethod.Get, "/templates/$templateId").status)
    }
}
