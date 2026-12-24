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
import java.math.BigDecimal

/** SESSION-01/02/04, HISTORY-01 and TEMPLATE-01 on the client: controller rules with a fake gateway, API contract with MockWebServer. */
@OptIn(ExperimentalCoroutinesApi::class)
class SessionControllerTest {
    private fun item(id: String, status: String = "PENDING") = SessionItem(id, "Món $id", "r1", null, Quantity.parse("1"), "hộp", "RECOMMENDED", Money("VND", BigDecimal("15000")), status)
    private fun session(version: Int = 1) = ShoppingSession("s1", version, "plan-one", "IN_PROGRESS", listOf(item("a"), item("b")),
        samplePlan().plan.budgetSummary, Money("VND", BigDecimal.ZERO), true, null)
    @org.junit.Test fun checklistFollowsRouteOrderAndKeepsCustomItemsLast() {
        fun at(id: String, retailer: String?) = item(id).copy(retailerId = retailer)
        fun stop(seq: Int, retailer: String) = RouteStop("st$seq", seq, retailer, "Stop $seq", null, GeoPoint(10.0, 106.0), "GEOAPIFY:$seq", 0.0, 0.0)
        val items = listOf(at("custom", null), at("bhx", "r2"), at("wm", "r1"), at("lotte", "r3"))
        val route = ShoppingRoute("route", "ACTIVE", listOf(stop(2, "r2"), stop(1, "r1")), emptyList(), 0.0, 0.0, emptyList(), emptyList(), emptyList())
        assertEquals(listOf("r1", "r2", "r3", null), checklistGroups(session().copy(items = items, route = route)).map { it.first })
        assertEquals(listOf("r2", "r1", "r3", null), checklistGroups(session().copy(items = items)).map { it.first })
    }
    private fun finalized() = samplePlan(version = 5).let { it.copy(plan = it.plan.copy(status = PlanState.FINALIZED, revision = 1), currentFinalizedRevision = 1) }
    private class Gateway(var current: ShoppingSession) : PlanGateway {
        val starts = mutableListOf<PlanMutation>(); val outcomes = mutableListOf<Pair<String, JSONObject>>(); val completes = mutableListOf<JSONObject>()
        val templateSaves = mutableListOf<PlanMutation>(); val deleted = mutableListOf<String>(); var saved = emptyList<ShoppingTemplate>()
        var startFailure: Exception? = null; var failure: Exception? = null; var templateFailure: Exception? = null
        override suspend fun planMaxStores() = 3
        override suspend fun planReferences(kind: String, cursor: String?) = PlanReferencePage(emptyList(), null)
        override suspend fun planStores(retailerId: String?, query: String, cursor: String?) = PlanStorePage(emptyList(), null, emptyList(), emptyList())
        override suspend fun planStore(id: String) = PlanStore(id, "r1", "Store", null, false)
        override suspend fun plans(cursor: String?) = PlanPage(emptyList(), null)
        override suspend fun plan(id: String) = samplePlan()
        override suspend fun savePlan(mutation: PlanMutation) = samplePlan()
        override suspend fun startSession(planId: String, mutation: PlanMutation): ShoppingSession { starts += mutation; startFailure?.let { startFailure = null; throw it }; return current }
        override suspend fun session(id: String) = current
        override suspend fun sessionOutcome(sessionId: String, itemId: String, mutation: PlanMutation): ShoppingSession {
            val body = JSONObject(mutation.body); outcomes += itemId to body; failure?.let { throw it }
            current = current.copy(version = current.version + 1, items = current.items.map { if (it.id == itemId) it.copy(status = body.getString("status")) else it })
            return current
        }
        override suspend fun completeSession(sessionId: String, mutation: PlanMutation): ShoppingHistory {
            completes += JSONObject(mutation.body)
            return ShoppingHistory("h1", "plan-one", current.items.map { if (it.status == "PENDING") it.copy(status = "SKIPPED_AT_COMPLETION") else it },
                Money("VND", BigDecimal("15000")), true, "2026-11-15T03:00:00Z")
        }
        val proposals = mutableListOf<JSONObject>(); val routes = mutableListOf<JSONObject>(); val confirms = mutableListOf<Pair<String, PlanMutation>>()
        var routeRequired = false; var routeProposal = RouteProposal("rp", null, null, null, "Không tìm thấy chi nhánh"); var confirmFailure: Exception? = null
        override suspend fun catalog(planId: String, filter: CatalogFilter, cursor: String?) = CatalogPage(listOf(catalogOffer()), null, "READY", emptyList(), emptyList())
        override suspend fun proposeItem(sessionId: String, mutation: PlanMutation): ItemProposal {
            proposals += JSONObject(mutation.body); return ItemProposal("p${proposals.size}", current.version, routeRequired, emptyList())
        }
        override suspend fun proposeRoute(sessionId: String, mutation: PlanMutation): RouteProposal { routes += JSONObject(mutation.body); return routeProposal }
        override suspend fun confirmItem(sessionId: String, proposalId: String, mutation: PlanMutation): ShoppingSession {
            confirms += proposalId to mutation; confirmFailure?.let { confirmFailure = null; throw it }
            current = current.copy(version = current.version + 1); return current
        }
        override suspend fun histories(cursor: String?) = HistoryPage(emptyList(), null)
        override suspend fun saveTemplate(mutation: PlanMutation): ShoppingTemplate {
            templateSaves += mutation; templateFailure?.let { templateFailure = null; throw it }
            return ShoppingTemplate("t1", 1, JSONObject(mutation.body).getString("name"), listOf(TemplateItem("ti", "Món a", Quantity.parse("1"), "hộp", "RECOMMENDED")),
                "2026-11-15T03:00:00Z").also { saved = listOf(it) }
        }
        override suspend fun templates(cursor: String?) = TemplatePage(saved, null)
        override suspend fun deleteTemplate(id: String, version: Int) { deleted += id }
    }
    private class Counters { var closed = 0; var ended = 0 }
    private fun TestScope.controller(g: Gateway, counters: Counters = Counters()) =
        SessionController(g, backgroundScope + UnconfinedTestDispatcher(testScheduler), { counters.closed++ }, { counters.ended++ })

    @Test fun startTickRemoveRestoreAndCompleteWithConfirmedSkips() = runTest {
        val g = Gateway(session()); val counters = Counters(); val c = controller(g, counters)
        c.start(samplePlan()); assertFalse("a Plan without a finalized revision cannot start", c.state.value.open)
        c.start(finalized())
        val start = JSONObject(g.starts.single().body)
        assertEquals(5, start.getInt("expected_version")); assertEquals(1, start.getInt("plan_revision")); assertFalse("no route before ROUTE-01", start.has("route_id"))
        assertTrue(c.state.value.open); assertEquals(1, c.state.value.session!!.version)
        c.onAction(SessionAction.Outcome("a", "PURCHASED"))
        assertEquals("PURCHASED", g.outcomes.single().second.getString("status")); assertEquals(1, g.outcomes.single().second.getInt("expected_version"))
        assertFalse("the checklist never sends a price", g.outcomes.single().second.has("actual_price"))
        c.onAction(SessionAction.Outcome("a", "REMOVED_BY_USER")); c.onAction(SessionAction.Outcome("a", "PURCHASED")); c.onAction(SessionAction.Outcome("a", "REPLACED"))
        assertEquals("only moves to or from PENDING are sent", 1, g.outcomes.size)
        c.onAction(SessionAction.Outcome("b", "REMOVED_BY_USER")); c.onAction(SessionAction.Outcome("b", "PENDING"))
        assertEquals(listOf("REMOVED_BY_USER", "PENDING"), g.outcomes.drop(1).map { it.second.getString("status") }); assertEquals(4, c.state.value.session!!.version)
        c.onAction(SessionAction.ConfirmComplete); assertTrue("completion needs the confirmation dialog first", g.completes.isEmpty())
        c.onAction(SessionAction.AskComplete); assertTrue(c.state.value.confirmComplete)
        c.onAction(SessionAction.CancelComplete); c.onAction(SessionAction.AskComplete); c.onAction(SessionAction.ConfirmComplete)
        val body = g.completes.single(); val skipped = body.getJSONArray("confirmed_skip_pending_ids")
        assertEquals(4, body.getInt("expected_version")); assertEquals(1, skipped.length()); assertEquals("b", skipped.getString(0))
        val s = c.state.value
        assertNull(s.session); assertEquals("h1", s.history?.id); assertEquals(listOf("h1"), s.histories.map { it.id }); assertFalse(s.busy)
        c.onAction(SessionAction.Close); assertEquals(1, counters.closed)
        c.close(); assertFalse(c.state.value.open); assertEquals("Home lists survive closing the flow", 1, c.state.value.histories.size)
        c.onAction(SessionAction.OpenHistory("h1")); assertTrue(c.state.value.open); assertEquals("h1", c.state.value.history?.id)
    }
    @Test fun removingAsksFirstAndReplacingConfirmsOnceWithoutARouteChange() = runTest {
        val g = Gateway(session()); val c = controller(g); c.start(finalized())
        c.onAction(SessionAction.AskRemove("a")); assertEquals("a", c.state.value.askRemove?.id)
        c.onAction(SessionAction.CancelRemove); assertTrue("closing the question keeps the item pending", g.outcomes.isEmpty())
        c.onAction(SessionAction.AskRemove("a")); c.onAction(SessionAction.StartChange("a"))
        assertNull(c.state.value.askRemove); assertEquals("a", c.state.value.change?.replaces?.id); assertEquals(1, c.picker.state.value.items.size)
        c.onAction(SessionAction.SubmitChange); assertTrue("nothing chosen yet", g.proposals.isEmpty())
        c.picker.onAction(CatalogAction.Add(catalogOffer("new")))
        val step = c.state.value.change!!.quantity; assertEquals("another unit starts from the product's own step", catalogOffer().product!!.quantityStep, step)
        c.onAction(SessionAction.ChangeQuantity(-1)); assertEquals("never zero", step, c.state.value.change!!.quantity)
        c.onAction(SessionAction.ChangeQuantity(2))
        g.confirmFailure = AuthFailure.Network(); c.onAction(SessionAction.SubmitChange)
        val body = g.proposals.single()
        assertEquals("REPLACE", body.getString("kind")); assertEquals("a", body.getString("item_id")); assertEquals("new", body.getJSONObject("offer_ref").getString("id"))
        assertEquals("0.3", body.getString("quantity")); assertEquals(1, body.getInt("expected_version"))
        assertNotNull(c.state.value.error); assertNotNull(c.state.value.change)
        c.onAction(SessionAction.SubmitChange)
        assertEquals("a lost answer resends the same confirmation, not a second item", g.confirms[0], g.confirms[1]); assertEquals(1, g.proposals.size)
        assertFalse(JSONObject(g.confirms.last().second.body).getBoolean("accept_route_change"))
        assertNull(c.state.value.change); assertEquals(2, c.state.value.session!!.version); assertNull(c.state.value.error)
    }
    @Test fun addingAProductAlreadyWaitingRaisesItsTotalInsteadOfASecondLine() = runTest {
        val product = catalogOffer("new").product!!
        val waiting = item("a").copy(productId = product.id, quantity = Quantity.parse("0.2"))
        val g = Gateway(session().copy(items = listOf(item("bought", "PURCHASED").copy(productId = product.id), waiting, item("b")))); val c = controller(g); c.start(finalized())
        c.onAction(SessionAction.StartChange()); c.picker.onAction(CatalogAction.Add(catalogOffer("new")))
        assertEquals("a", c.state.value.change!!.merges?.id); assertEquals("0.3", c.state.value.change!!.quantity.value)
        c.onAction(SessionAction.CancelChange); assertNull("another product starts clean", c.state.value.change!!.old)
        c.picker.onAction(CatalogAction.Add(catalogOffer("new"))); c.onAction(SessionAction.SubmitChange)
        val body = g.proposals.single(); assertEquals("REPLACE", body.getString("kind")); assertEquals("a", body.getString("item_id")); assertEquals("0.3", body.getString("quantity"))
        // Replacing another item keeps its own meaning; a bought item is never touched.
        c.onAction(SessionAction.StartChange("b")); c.picker.onAction(CatalogAction.Add(catalogOffer("new"))); assertEquals("b", c.state.value.change!!.old?.id)
        // The replaced line stays in the history but is not something the User failed to buy.
        fun counts(vararg status: String) = historyCounts(ShoppingHistory("h", "p", status.map { item(it, it) }, Money("VND", BigDecimal.ONE), true, "2026-11-15T03:00:00Z"))
        assertEquals("1/1 món đã mua", counts("PURCHASED", "REPLACED")); assertEquals("1/2 món đã mua · 1 món không mua", counts("PURCHASED", "REPLACED", "REMOVED_BY_USER"))
    }
    @Test fun aPlaceOutsideTheRouteNeedsAReviewedRouteBeforeAnythingChanges() = runTest {
        val g = Gateway(session()); val c = controller(g); c.start(finalized()); g.routeRequired = true
        c.onAction(SessionAction.StartChange()); c.picker.onAction(CatalogAction.Add(catalogOffer("new"))); c.onAction(SessionAction.SubmitChange)
        assertEquals("ADD", g.proposals.single().getString("kind")); assertTrue(c.state.value.change!!.locating); assertTrue(g.confirms.isEmpty())
        c.onAction(SessionAction.Located(null)); assertNotNull(c.state.value.error); assertTrue(g.routes.isEmpty())
        c.onAction(SessionAction.SubmitChange); assertEquals("the same proposal is located again", 1, g.proposals.size)
        c.onAction(SessionAction.Located(GeoPoint(10.0, 106.0)))
        assertEquals("p1", g.routes.single().getString("item_change_proposal_id")); assertEquals("Không tìm thấy chi nhánh", c.state.value.error)
        c.onAction(SessionAction.AcceptRoute); assertTrue("a failed route cannot be accepted", g.confirms.isEmpty())
        g.routeProposal = RouteProposal("rp2", ShoppingRoute("rp2", "READY", emptyList(), emptyList(), 0.0, 0.0, emptyList(), emptyList(), emptyList()), 1200.0, 300.0, null)
        c.onAction(SessionAction.SubmitChange); c.onAction(SessionAction.Located(GeoPoint(10.0, 106.0)))
        assertNotNull(c.state.value.change!!.route!!.route); assertTrue("still nothing changed", g.confirms.isEmpty())
        c.onAction(SessionAction.CancelChange); assertNull("back to the picker", c.state.value.change!!.offer)
        c.picker.onAction(CatalogAction.Add(catalogOffer("new"))); c.onAction(SessionAction.SubmitChange); c.onAction(SessionAction.Located(GeoPoint(10.0, 106.0)))
        g.confirmFailure = AuthFailure.Http(409, "PROPOSAL_EXPIRED", emptyMap(), null); c.onAction(SessionAction.AcceptRoute)
        assertNull("an expired proposal must be made again", c.state.value.change!!.proposal); assertNotNull(c.state.value.error)
        c.onAction(SessionAction.SubmitChange); c.onAction(SessionAction.Located(GeoPoint(10.0, 106.0))); c.onAction(SessionAction.AcceptRoute)
        val body = JSONObject(g.confirms.last().second.body)
        assertTrue(body.getBoolean("accept_route_change")); assertEquals("rp2", body.getString("route_proposal_id")); assertNull(c.state.value.change)
        g.confirmFailure = AuthFailure.Http(409, "VERSION_CONFLICT", emptyMap(), null); g.routeRequired = false
        c.onAction(SessionAction.StartChange()); c.picker.onAction(CatalogAction.Add(catalogOffer("new"))); c.onAction(SessionAction.SubmitChange)
        assertNull("the reloaded checklist is shown instead", c.state.value.change); assertNotNull(c.state.value.error)
        assertEquals("Xa hơn 1,2 km · lâu hơn 5 phút", routeDelta(1200.0, 300.0)); assertEquals("Gần như không đổi so với tuyến cũ", routeDelta(10.0, null))
    }
    @Test fun versionConflictReloadsTheSessionAndKeepsTheChecklist() = runTest {
        val g = Gateway(session()); val c = controller(g); c.start(finalized())
        g.failure = AuthFailure.Http(409, "VERSION_CONFLICT", emptyMap(), null); g.current = g.current.copy(version = 9)
        c.onAction(SessionAction.Outcome("a", "PURCHASED"))
        assertNotNull(c.state.value.error); assertEquals(9, c.state.value.session!!.version); assertFalse(c.state.value.busy)
    }
    @Test fun failedStartIsRetriedWithTheSameKeyAndSessionEndClearsState() = runTest {
        val g = Gateway(session()); val counters = Counters(); val c = controller(g, counters)
        g.startFailure = AuthFailure.Network(); c.start(finalized())
        assertTrue(c.state.value.open); assertNull(c.state.value.session); assertNotNull(c.state.value.error)
        c.onAction(SessionAction.Retry)
        assertEquals(2, g.starts.size); assertEquals(g.starts[0], g.starts[1]); assertNotNull(c.state.value.session)
        g.failure = AuthFailure.SessionEnded(); c.onAction(SessionAction.Outcome("a", "PURCHASED"))
        assertEquals(1, counters.ended); assertEquals(SessionUiState(), c.state.value)
    }
    @Test fun templateNeedsANameOneSourceAndRetriesWithTheSameKey() = runTest {
        val g = Gateway(session()); val c = controller(g)
        c.onAction(SessionAction.AskTemplate()); c.onAction(SessionAction.AskTemplate("plan", "history")); assertNull("exactly one source", c.state.value.template)
        c.onAction(SessionAction.AskTemplate(historyId = "h1")); c.onAction(SessionAction.SaveTemplate)
        assertNotNull(c.state.value.template?.error); assertTrue(g.templateSaves.isEmpty())
        c.onAction(SessionAction.TemplateName("  Đi chợ tuần  ")); g.templateFailure = AuthFailure.Network(); c.onAction(SessionAction.SaveTemplate)
        assertNotNull(c.state.value.template?.error); assertFalse(c.state.value.template!!.saved)
        c.onAction(SessionAction.SaveTemplate)
        assertEquals(2, g.templateSaves.size); assertEquals("an unconfirmed save is resent unchanged", g.templateSaves[0], g.templateSaves[1])
        val body = JSONObject(g.templateSaves.last().body)
        assertEquals("Đi chợ tuần", body.getString("name")); assertEquals("h1", body.getString("source_history_id")); assertFalse(body.has("source_plan_id"))
        assertTrue(c.state.value.template!!.saved); assertEquals(listOf("t1"), c.state.value.templates.map { it.id })
        c.onAction(SessionAction.CancelTemplate); assertNull(c.state.value.template)
        c.onAction(SessionAction.DeleteTemplate("t1")); assertEquals("t1", c.state.value.confirmDelete?.id)
        c.onAction(SessionAction.ConfirmDelete)
        assertEquals(listOf("t1"), g.deleted); assertTrue(c.state.value.templates.isEmpty()); assertNull(c.state.value.confirmDelete)
    }

    private val offer = """{"ref":{"kind":"CATALOG","id":"o1"},"version":"v1","product":null,"store_product_id":null,"retailer_id":"r1","store_id":null,"price":"15000",
        "currency":"VND","source":"FIXTURE","observed_at":"2026-11-01T00:00:00Z","price_scope":"RETAILER","freshness":"FRESH","stock_status":"UNKNOWN","confidence":null,
        "list_price":null,"promotion":null,"unit_price":null,"warnings":[]}"""
    private fun itemJson(id: String, status: String, priced: Boolean) = """{"id":"$id","source_item_id":"p-$id","product_id":${if (priced) "\"prod\"" else "null"},
        "product_snapshot":${if (priced) """{"id":"prod","name":"Sữa thử nghiệm","category_id":"c","unit":"hộp","quantity_step":"1"}""" else "null"},
        "custom_name":${if (priced) "null" else "\"Rau tự thêm\""},"category_id":null,"offer_ref":${if (priced) """{"kind":"CATALOG","id":"o1"}""" else "null"},
        "retailer_id":${if (priced) "\"r1\"" else "null"},"store_id":null,"store_snapshot":null,"quantity":"2","unit":"hộp","priority":"ESSENTIAL",
        "selected_price_snapshot":${if (priced) offer else "null"},"status":"$status","origin":"INITIAL_PLAN","replaces_session_item_id":null}"""
    private fun sessionJson() = """{"data":{"id":"s1","version":2,"plan_id":"p1","plan_revision":1,"status":"IN_PROGRESS","items":[${itemJson("i1", "PURCHASED", true)},${itemJson("i2", "PENDING", false)}],
        "active_route":null,"active_budget":{"currency":"VND","budget":"500000","selected_total":"30000","remaining_budget":"470000","is_complete":false,
        "missing_price_item_ids":["i2"],"over_budget_amount":"0","warnings":[]},"purchased_total":"30000","purchased_total_complete":true,
        "missing_purchased_price_item_ids":[],"history_id":null,"warnings":[]}}"""
    @Test fun apiSendsChangeRequestsAndDecodesProposalsAndComparisons() = runTest {
        val server = MockWebServer(); server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        try {
            val api = AuthApi(server.url("/api/v1/").newBuilder().host("127.0.0.1").build().toString(), allowLocalHttp = true)
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"data":{"id":"p1","input_version":2,"route_recalculation_required":true,"warnings":[]}}"""))
            assertTrue(api.proposeItem("access", "s1", PlanMutation("k", "{}")).routeRequired); assertEquals("/api/v1/shopping-sessions/s1/item-change-proposals", server.takeRequest().path)
            server.enqueue(MockResponse().setResponseCode(202).setBody("""{"data":{"id":"rp","status":"FAILED","proposed_route":null,"distance_delta_meters":null,"duration_delta_seconds":null,
                "error":{"code":"NO_STORE_FOUND","message":"Không thấy chi nhánh"},"warnings":[]}}"""))
            assertEquals("Không thấy chi nhánh", api.proposeRoute("access", "s1", PlanMutation("k", "{}")).error); assertEquals("/api/v1/shopping-sessions/s1/route-update-proposals", server.takeRequest().path)
            server.enqueue(MockResponse().setBody(sessionJson()))
            assertEquals(2, api.confirmItem("access", "s1", "p1", PlanMutation("p1", "{}")).version)
            server.takeRequest().let { assertEquals("/api/v1/shopping-sessions/s1/item-change-proposals/p1/confirm", it.path); assertEquals("p1", it.getHeader("Idempotency-Key")) }
            server.enqueue(MockResponse().setBody("""{"data":{"groups":[{"product":{"id":"prod","name":"Rau 300g"},"offers":[${offer.replace("\"unit_price\":null", "\"unit_price\":\"50000\"")}],
                "match_type":"EQUIVALENT","match_confidence":null,"requires_confirmation":true,"unit_price_unit":"kg","cheapest_offer_id":"o1"}],"next_cursor":null,"warnings":[]}}"""))
            val group = api.comparisons("access", "p1", CatalogFilter(query = "rau", category = "c"), null).groups.single()
            assertTrue(group.equivalent); assertEquals("o1", group.cheapestId); assertEquals(BigDecimal("50000"), group.offers.single().unitPrice!!.amount)
            server.takeRequest().requestUrl!!.let { assertEquals("/api/v1/plans/p1/product-comparisons", it.encodedPath); assertEquals("rau", it.queryParameter("q")); assertEquals("c", it.queryParameter("category_id")) }
        } finally { server.shutdown() }
    }
    private fun historyJson() = """{"id":"h1","session_id":"s1","plan_id":"p1","plan_revision":1,"initial_items":[],"final_items":[${itemJson("i1", "PURCHASED", true)},${itemJson("i2", "SKIPPED_AT_COMPLETION", false)}],
        "final_purchased_total":"30000","is_complete":true,"missing_purchased_price_item_ids":[],"currency":"VND","completed_at":"2026-11-15T03:00:00.123Z","warnings":[]}"""

    @Test fun historyLinksAReplacementWithTheItemItReplaced() {
        val old = item("cũ", "REPLACED"); val new = item("mới", "PURCHASED").copy(origin = "REPLACEMENT", replacesId = "cũ"); val added = item("thêm", "PURCHASED").copy(origin = "ADDED_DURING_SHOPPING"); val plain = item("thường", "PURCHASED")
        val items = listOf(old, new, added, plain)
        assertEquals(listOf("Thay bằng Món mới ×1", "Thay cho Món cũ ×1", "Thêm lúc mua", null), items.map { historyNote(it, items) })
    }
    @Test fun apiResumesAnActiveSessionAndDecodesSnapshotsWithoutInventingPrices() = runTest {
        val server = MockWebServer(); server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        try {
            val api = AuthApi(server.url("/api/v1/").newBuilder().host("127.0.0.1").build().toString(), allowLocalHttp = true)
            server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":{"code":"INVALID_STATE","message":"x","details":{"session_id":"s1"},"retryable":false}}"""))
            server.enqueue(MockResponse().setBody(sessionJson()))
            val session = api.startSession("access", "p1", PlanMutation("start-key", """{"expected_version":5,"plan_revision":1}"""))
            val post = server.takeRequest(); val resume = server.takeRequest()
            assertEquals("POST", post.method); assertEquals("/api/v1/plans/p1/shopping-sessions", post.path); assertEquals("start-key", post.getHeader("Idempotency-Key"))
            assertEquals("GET", resume.method); assertEquals("/api/v1/shopping-sessions/s1", resume.path)
            assertEquals(2, session.version); assertEquals(BigDecimal("30000"), session.purchasedTotal.amount); assertFalse(session.budget.complete)
            val (priced, custom) = session.items
            assertEquals(listOf("Sữa thử nghiệm", "PURCHASED", "r1"), listOf(priced.name, priced.status, priced.retailerId)); assertEquals(BigDecimal("15000"), priced.price!!.amount)
            assertEquals("Rau tự thêm", custom.name); assertNull("a missing price stays unknown, never 0", custom.price)
            // A 409 without an active Session is still an error.
            server.enqueue(MockResponse().setResponseCode(409).setBody("""{"error":{"code":"INVALID_STATE","message":"x","details":{},"retryable":false}}"""))
            try { api.startSession("access", "p1", PlanMutation("k", "{}")); fail() } catch (failure: AuthFailure.Http) { assertEquals("INVALID_STATE", failure.code) }
            server.takeRequest()

            server.enqueue(MockResponse().setBody(sessionJson()))
            api.sessionOutcome("access", "s1", "i2", PlanMutation("tick", """{"expected_version":2,"status":"PURCHASED"}"""))
            server.takeRequest().let { assertEquals("PATCH", it.method); assertEquals("/api/v1/shopping-sessions/s1/items/i2/outcome", it.path); assertEquals("tick", it.getHeader("Idempotency-Key")) }
            server.enqueue(MockResponse().setBody("""{"data":{"session":${JSONObject(sessionJson()).getJSONObject("data")},"history":${historyJson()}}}"""))
            val history = api.completeSession("access", "s1", PlanMutation("done", """{"expected_version":2,"confirmed_skip_pending_ids":["i2"]}"""))
            assertEquals("/api/v1/shopping-sessions/s1/complete", server.takeRequest().path)
            assertEquals("h1", history.id); assertEquals(listOf("INITIAL_PLAN" to null, "INITIAL_PLAN" to null), history.items.map { it.origin to it.replacesId }); assertEquals(listOf("PURCHASED", "SKIPPED_AT_COMPLETION"), history.items.map { it.status }); assertTrue(history.complete)
            server.enqueue(MockResponse().setBody("""{"data":{"items":[${historyJson()}],"next_cursor":"next"}}"""))
            val page = api.histories("access", "after")
            assertEquals("next", page.nextCursor); assertEquals("after", server.takeRequest().requestUrl!!.queryParameter("cursor"))

            val template = """{"id":"t1","version":1,"name":"Đi chợ","source_plan_id":null,"source_history_id":"h1","created_at":"2026-11-15T03:00:00Z",
                "items":[{"id":"ti","product_id":"prod","custom_name":null,"name":"Sữa thử nghiệm","quantity":"2","unit":"hộp","priority":"ESSENTIAL"}]}"""
            server.enqueue(MockResponse().setResponseCode(201).setBody("""{"data":$template}"""))
            assertEquals("Sữa thử nghiệm", api.saveTemplate("access", PlanMutation("save", """{"name":"Đi chợ","source_history_id":"h1"}""")).items.single().name)
            server.takeRequest().let { assertEquals("POST", it.method); assertEquals("/api/v1/templates", it.path); assertEquals("save", it.getHeader("Idempotency-Key")) }
            server.enqueue(MockResponse().setBody("""{"data":{"items":[$template],"next_cursor":null}}"""))
            assertEquals("t1", api.templates("access", null).items.single().id); server.takeRequest()
            server.enqueue(MockResponse().setResponseCode(204))
            api.deleteTemplate("access", "t1", 1)
            server.takeRequest().let { assertEquals("DELETE", it.method); assertEquals("1", it.requestUrl!!.queryParameter("expected_version")); assertNotNull(it.getHeader("Idempotency-Key")) }
            server.enqueue(MockResponse().setBody(sessionJson().replace("\"purchased_total\":\"30000\"", "\"purchased_total\":30000")))
            try { api.session("access", "s1"); fail("money must be a decimal string") } catch (_: AuthFailure.InvalidResponse) { }
        } finally { server.shutdown() }
    }
}
