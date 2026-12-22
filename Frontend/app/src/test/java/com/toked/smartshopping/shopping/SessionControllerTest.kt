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
    private fun historyJson() = """{"id":"h1","session_id":"s1","plan_id":"p1","plan_revision":1,"initial_items":[],"final_items":[${itemJson("i1", "PURCHASED", true)},${itemJson("i2", "SKIPPED_AT_COMPLETION", false)}],
        "final_purchased_total":"30000","is_complete":true,"missing_purchased_price_item_ids":[],"currency":"VND","completed_at":"2026-11-15T03:00:00.123Z","warnings":[]}"""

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
            assertEquals("h1", history.id); assertEquals(listOf("PURCHASED", "SKIPPED_AT_COMPLETION"), history.items.map { it.status }); assertTrue(history.complete)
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
