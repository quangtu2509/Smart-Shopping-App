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

/** TEMPLATE-02 on the client: the Plan form saves through API-TEMPLATE-05, polls the Run and adds only confirmed exact matches. */
@OptIn(ExperimentalCoroutinesApi::class)
class TemplateReuseTest {
    private val template = ShoppingTemplate("t1", 3, "Đi chợ tuần", listOf(
        TemplateItem("milk", "Sữa", Quantity.parse("2"), "hộp", "ESSENTIAL"), TemplateItem("herb", "Rau tự ghi", Quantity.parse("1"), "bó", "OPTIONAL")), "2026-11-15T00:00:00Z")
    private fun offer(id: String, retailer: String, price: String?) = catalogOffer(id, price).copy(retailerId = retailer)
    private fun run(status: String) = ReuseRun("run-1", "plan-new", status, template.items,
        if (status != "SUCCEEDED") emptyList() else listOf(ReuseMatch("milk", "EXACT", listOf(offer("o-cheap", "r1", "20000"), offer("o-other", "r2", "25000"))),
            ReuseMatch("herb", "MISSING", emptyList())), null)

    private class Gateway(val runs: ArrayDeque<ReuseRun>) : PlanGateway {
        val reuses = mutableListOf<Pair<String, PlanMutation>>(); val accepts = mutableListOf<JSONObject>(); var polls = 0
        var acceptFailure: Exception? = null; var reuseFailure: Exception? = null
        var view = samplePlan("plan-new", version = 2).let { it.copy(plan = it.plan.copy(status = PlanState.BROWSING_PRODUCTS, catalogStatus = "READY")) }
        override suspend fun planMaxStores() = 3
        override suspend fun planReferences(kind: String, cursor: String?) = PlanReferencePage(
            if (kind == "retailers") listOf(PlanReference("r1", "Chuỗi 1", "ACTIVE"), PlanReference("r2", "Chuỗi 2", "ACTIVE")) else listOf(PlanReference("c1", "Food", "ACTIVE")), null)
        override suspend fun planStores(retailerId: String?, query: String, cursor: String?) = PlanStorePage(emptyList(), null, emptyList(), emptyList())
        override suspend fun planStore(id: String) = PlanStore(id, "r1", "Store", null, false)
        override suspend fun plans(cursor: String?) = PlanPage(emptyList(), null)
        override suspend fun plan(id: String) = view
        override suspend fun savePlan(mutation: PlanMutation): ShoppingPlanView = error("a template Plan is created by API-TEMPLATE-05")
        override suspend fun reuseTemplate(templateId: String, mutation: PlanMutation): ReuseRun {
            reuses += templateId to mutation; reuseFailure?.let { reuseFailure = null; throw it }; return runs.removeFirst()
        }
        override suspend fun reuseRun(planId: String, runId: String): ReuseRun { polls++; return if (runs.size > 1) runs.removeFirst() else runs.first() }
        override suspend fun acceptMatches(planId: String, mutation: PlanMutation): ShoppingPlanView {
            accepts += JSONObject(mutation.body); acceptFailure?.let { acceptFailure = null; throw it }
            view = view.copy(plan = view.plan.copy(version = 3, status = PlanState.BUILDING_LIST)); return view
        }
        override suspend fun histories(cursor: String?) = HistoryPage(emptyList(), null)
        override suspend fun templates(cursor: String?) = TemplatePage(emptyList(), null)
    }
    /** advanceUntilIdle skips backgroundScope work; polling delays live there, so move virtual time explicitly. */
    private fun TestScope.settle() { advanceTimeBy(200_000); runCurrent() }
    private fun TestScope.fill(g: Gateway): PlanController {
        val c = PlanController(g, backgroundScope + UnconfinedTestDispatcher(testScheduler)) {}
        c.onAction(PlanAction.Reuse(template))
        assertEquals(PlanStep.BUDGET, c.state.value.step); assertEquals(template, c.state.value.template)
        c.onAction(PlanAction.Budget("300000")); c.onAction(PlanAction.Continue)
        c.onAction(PlanAction.Retailer("r1")); c.onAction(PlanAction.Retailer("r2")); c.onAction(PlanAction.Continue); c.onAction(PlanAction.Category("c1"))
        return c
    }

    @Test fun reuseSavesDraftPollsRunAndAcceptsOnlyChosenExactMatches() = runTest {
        val g = Gateway(ArrayDeque(listOf(run("RUNNING"), run("RUNNING"), run("SUCCEEDED")))); val c = fill(g)
        c.onAction(PlanAction.Continue); settle()
        val (templateId, mutation) = g.reuses.single(); val body = JSONObject(mutation.body)
        assertEquals("t1", templateId); assertEquals(3, body.getInt("expected_template_version")); assertEquals("300000", body.getString("budget"))
        assertEquals(2, body.getJSONArray("selections").length()); assertNull("a new Plan, not an edit", mutation.planId)
        var reuse = c.state.value.reuse!!
        assertEquals(PlanStep.DETAIL, c.state.value.step); assertEquals("SUCCEEDED", reuse.run.status); assertFalse(reuse.polling); assertEquals(2, g.polls)
        assertEquals("cheapest exact offer preselected; missing need never chosen", mapOf("milk" to "o-cheap"), reuse.chosen)
        c.onAction(PlanAction.ToggleMatch("herb")); assertEquals(mapOf("milk" to "o-cheap"), c.state.value.reuse!!.chosen)
        c.onAction(PlanAction.ChooseOffer("milk", "not-a-candidate")); assertEquals("o-cheap", c.state.value.reuse!!.chosen["milk"])
        c.onAction(PlanAction.ChooseOffer("milk", "o-other"))
        c.onAction(PlanAction.ToggleMatch("milk")); assertTrue(c.state.value.reuse!!.chosen.isEmpty())
        c.onAction(PlanAction.AcceptMatches); assertTrue("nothing chosen, nothing sent", g.accepts.isEmpty())
        c.onAction(PlanAction.ToggleMatch("milk")); c.onAction(PlanAction.ChooseOffer("milk", "o-other"))
        c.onAction(PlanAction.AcceptMatches); settle()
        val accept = g.accepts.single(); val match = accept.getJSONArray("matches").getJSONObject(0)
        assertEquals(2, accept.getInt("expected_version")); assertEquals("run-1", accept.getString("run_id")); assertEquals(1, accept.getJSONArray("matches").length())
        assertEquals("milk", match.getString("template_item_id")); assertEquals("o-other", match.getJSONObject("offer_ref").getString("id"))
        assertEquals("2", match.getString("quantity")); assertFalse("the server takes priority from the template", match.has("priority"))
        assertNull(c.state.value.reuse); assertNull(c.state.value.template); assertTrue("the filled Plan opens on its list", c.state.value.listOpen)
        assertEquals(PlanState.BUILDING_LIST, c.list.state.value.view?.plan?.status)
    }
    @Test fun equivalentMatchesWaitForTheUsersChoice() = runTest {
        val matches = listOf(ReuseMatch("milk", "EQUIVALENT", listOf(offer("o-near", "r1", "20000"))), ReuseMatch("herb", "MISSING", emptyList()))
        val g = Gateway(ArrayDeque(listOf(run("SUCCEEDED").copy(matches = matches)))); val c = fill(g)
        c.onAction(PlanAction.Continue); settle()
        assertTrue("an equivalent is never preselected", c.state.value.reuse!!.chosen.isEmpty())
        c.onAction(PlanAction.ToggleMatch("milk")); assertEquals(mapOf("milk" to "o-near"), c.state.value.reuse!!.chosen)
        c.onAction(PlanAction.AcceptMatches); settle(); assertEquals(1, g.accepts.single().getJSONArray("matches").length())
    }
    @Test fun failedCatalogAndChangedPricesAreNotHiddenAndSaveRetriesTheSameKey() = runTest {
        val failedRun = run("FAILED").copy(error = "Chưa tải được sản phẩm của nơi mua.")
        val g = Gateway(ArrayDeque(listOf(run("RUNNING"), failedRun))); val c = fill(g)
        g.reuseFailure = AuthFailure.Network(); c.onAction(PlanAction.Continue); settle()
        assertNotNull(c.state.value.pending); c.onAction(PlanAction.Save); settle()
        assertEquals("an unconfirmed save is resent unchanged", g.reuses[0].second, g.reuses[1].second)
        assertEquals("FAILED", c.state.value.reuse!!.run.status); assertEquals(failedRun.error, c.state.value.reuse!!.error)
        c.onAction(PlanAction.AcceptMatches); assertTrue(g.accepts.isEmpty())
        g.runs.clear(); g.runs.add(run("SUCCEEDED")); c.onAction(PlanAction.RetryReuse); settle()
        assertEquals("SUCCEEDED", c.state.value.reuse!!.run.status)
        g.acceptFailure = AuthFailure.Http(409, "PRICE_CHANGED", emptyMap(), null)
        c.onAction(PlanAction.AcceptMatches); settle()
        assertNotNull("a changed price reloads the review with a notice", c.state.value.reuse?.error); assertEquals(1, g.accepts.size)
        c.onAction(PlanAction.SkipMatches); assertNull(c.state.value.reuse); assertTrue(c.state.value.catalogOpen)
    }
    @Test fun apiPostsReuseAndDecodesRunWithoutInventingPrices() = runTest {
        val server = MockWebServer(); server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        try {
            val api = AuthApi(server.url("/api/v1/").newBuilder().host("127.0.0.1").build().toString(), allowLocalHttp = true)
            val items = """[{"id":"milk","product_id":"prod","custom_name":null,"name":"Sữa","quantity":"2","unit":"hộp","priority":"ESSENTIAL"}]"""
            server.enqueue(MockResponse().setResponseCode(202).setBody("""{"data":{"id":"run-1","kind":"TEMPLATE_REUSE","resource_id":"plan-new","status":"RUNNING","input_version":2,
                "result":null,"error":null,"created_at":"2026-11-15T00:00:00Z","expires_at":"2026-11-16T00:00:00Z","items":$items}}"""))
            val started = api.reuseTemplate("access", "t1", PlanMutation("reuse-key", """{"expected_template_version":1}"""))
            server.takeRequest().let { assertEquals("POST", it.method); assertEquals("/api/v1/templates/t1/reuse", it.path); assertEquals("reuse-key", it.getHeader("Idempotency-Key")) }
            assertEquals("plan-new", started.planId); assertEquals("RUNNING", started.status); assertTrue(started.matches.isEmpty())
            val plan = JSONObject(javaClass.classLoader!!.getResource("shopping/plan-view.json")!!.readText()).getJSONObject("plan")
            val offer = """{"ref":{"kind":"CATALOG","id":"o1"},"version":"v1","product":null,"store_product_id":null,"retailer_id":"r1","store_id":null,"price":null,"currency":"VND",
                "source":null,"observed_at":null,"price_scope":"RETAILER","freshness":"UNKNOWN","stock_status":"UNKNOWN","confidence":null,"list_price":null,"promotion":null,"unit_price":null,"warnings":[]}"""
            server.enqueue(MockResponse().setBody("""{"data":{"id":"run-1","kind":"TEMPLATE_REUSE","resource_id":"plan-new","status":"SUCCEEDED","input_version":2,
                "result":{"plan":$plan,"matches":[{"template_item_id":"milk","match_type":"EXACT","candidate_offers":[$offer],"requires_confirmation":false}],"warnings":[]},
                "error":null,"created_at":"2026-11-15T00:00:00Z","expires_at":"2026-11-16T00:00:00Z","items":$items}}"""))
            val done = api.reuseRun("access", "plan-new", "run-1")
            assertEquals("/api/v1/plans/plan-new/template-reuse-runs/run-1", server.takeRequest().path)
            assertNull("missing price stays unknown", done.matches.single().candidates.single().price)
            server.enqueue(MockResponse().setBody("""{"data":{"id":"run-1","kind":"TEMPLATE_REUSE","resource_id":"plan-new","status":"SUCCEEDED","input_version":2,
                "result":{"plan":$plan,"matches":[{"template_item_id":"unknown","match_type":"EXACT","candidate_offers":[],"requires_confirmation":false}],"warnings":[]},
                "error":null,"created_at":"2026-11-15T00:00:00Z","expires_at":"2026-11-16T00:00:00Z","items":$items}}"""))
            try { api.reuseRun("access", "plan-new", "run-1"); fail("a match must refer to a run item") } catch (_: AuthFailure.InvalidResponse) { }
        } finally { server.shutdown() }
    }
}
