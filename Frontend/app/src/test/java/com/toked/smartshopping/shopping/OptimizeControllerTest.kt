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

/** COMPARE-02, OPTIMIZE-01/02 and SUGGEST-01 with a fake gateway; the API contract with MockWebServer. */
@OptIn(ExperimentalCoroutinesApi::class)
class OptimizeControllerTest {
    private val view = samplePlan(version = 3).let { it.copy(plan = it.plan.copy(status = PlanState.BUILDING_LIST)) }
    private fun option(id: String) = OptimizationOption(id, 1, listOf(OptimizationAction("a1", "REMOVE_ITEM", "i1", null, "Món tùy chọn", false), OptimizationAction("a2", "REALLOCATE_STORE", "i2", null, "Rẻ hơn", true)),
        emptyMap(), view.plan.budgetSummary, BigDecimal.TEN, 1, null, null, emptyList())
    private fun suggestion(id: String) = Suggestion(id, Offer(OfferRef("CATALOG", id), "v", null, null, "r1", null, "VND", null, null, null, "RETAILER", "FRESH", "UNKNOWN", null, null, null, null, emptyList()),
        Quantity.parse("1"), "OPTIONAL", "Đã mua 2 lần", BigDecimal.TEN, emptyList())
    private inner class Gateway : PlanGateway {
        val runs = mutableListOf<JSONObject>(); val accepts = mutableListOf<Pair<String, PlanMutation>>(); var failure: Exception? = null; var version = 3; var options = listOf(option("o1"), option("o2"))
        override suspend fun planMaxStores() = 3
        override suspend fun planReferences(kind: String, cursor: String?) = PlanReferencePage(emptyList(), null)
        override suspend fun planStores(retailerId: String?, query: String, cursor: String?) = PlanStorePage(emptyList(), null, emptyList(), emptyList())
        override suspend fun planStore(id: String) = PlanStore(id, "r1", "Store", null, false)
        override suspend fun plans(cursor: String?) = PlanPage(emptyList(), null)
        override suspend fun plan(id: String) = view.copy(plan = view.plan.copy(version = version))
        override suspend fun savePlan(mutation: PlanMutation) = view
        override suspend fun baskets(planId: String): BasketComparison { failure?.let { throw it }; return BasketComparison(emptyList(), emptyList()) }
        override suspend fun optimize(planId: String, mutation: PlanMutation): OptimizationRun { runs += JSONObject(mutation.body); failure?.let { throw it }; return OptimizationRun("run${runs.size}", options, emptyList()) }
        override suspend fun suggest(planId: String, mutation: PlanMutation): SuggestionRun { runs += JSONObject(mutation.body); failure?.let { throw it }; return SuggestionRun("run${runs.size}", listOf("s1", "s2").map(::suggestion), emptyList()) }
        override suspend fun acceptSuggestions(planId: String, runId: String, mutation: PlanMutation) = acceptOptimization(planId, runId, mutation)
        override suspend fun acceptOptimization(planId: String, runId: String, mutation: PlanMutation): ShoppingPlanView { accepts += runId to mutation; failure?.let { failure = null; throw it }; return plan(planId) }
    }
    private fun TestScope.controller(g: Gateway, seen: MutableList<Pair<Int, String?>> = mutableListOf()) =
        OptimizeController(g, backgroundScope + UnconfinedTestDispatcher(testScheduler), { v, applied -> seen += v.plan.version to applied }, {})

    @Test fun essentialChangesNeedConfirmationAndARetryKeepsItsKey() = runTest {
        val g = Gateway(); val seen = mutableListOf<Pair<Int, String?>>(); val c = controller(g, seen); c.defaultMode = "CHEAPEST"
        c.open(view, OptimizeScreen.OPTIONS); assertEquals("CHEAPEST", g.runs.single().getString("mode")); assertFalse(g.runs.single().has("start_location"))
        assertEquals("o1" to setOf("a1", "a2"), c.state.value.optionId to c.state.value.chosen)
        c.onAction(OptimizeAction.Accept); assertTrue(c.state.value.confirm); assertTrue(g.accepts.isEmpty())
        c.onAction(OptimizeAction.CancelEssential); assertFalse(c.state.value.confirm)
        g.failure = AuthFailure.Network(); c.onAction(OptimizeAction.Accept); c.onAction(OptimizeAction.ConfirmEssential); assertNotNull(c.state.value.error)
        g.version = 4; c.onAction(OptimizeAction.ConfirmEssential); assertEquals(1, g.accepts.map { it.second }.distinct().size); assertEquals(2, g.accepts.size)
        val body = JSONObject(g.accepts.last().second.body); assertEquals("""["a2"]""", body.getJSONArray("confirmed_essential_action_ids").toString()); assertEquals(3, body.getInt("expected_version"))
        assertFalse(c.state.value.open); assertEquals(4, seen.single().first); assertNotNull("the List says what was applied", seen.single().second)
    }
    @Test fun onlyTickedProposalsAreSent() = runTest {
        val g = Gateway(); val c = controller(g); c.open(view, OptimizeScreen.OPTIONS)
        c.onAction(OptimizeAction.Option("o2")); c.onAction(OptimizeAction.Toggle("a2")); c.onAction(OptimizeAction.Accept)
        val body = JSONObject(g.accepts.single().second.body); assertEquals("o2", body.getString("option_id")); assertEquals("""["a1"]""", body.getJSONArray("action_ids").toString())
        assertEquals(0, body.getJSONArray("confirmed_essential_action_ids").length())
        c.open(view, OptimizeScreen.OPTIONS); c.onAction(OptimizeAction.Toggle("a1")); c.onAction(OptimizeAction.Toggle("a2")); c.onAction(OptimizeAction.Accept); assertEquals("nothing ticked, nothing sent", 1, g.accepts.size)
    }
    @Test fun aStaleResultIsComputedAgainAndNotApplied() = runTest {
        val g = Gateway(); val seen = mutableListOf<Pair<Int, String?>>(); val c = controller(g, seen); c.open(view, OptimizeScreen.OPTIONS); c.onAction(OptimizeAction.Toggle("a2"))
        g.failure = AuthFailure.Http(409, "RESULT_STALE", emptyMap(), null); g.version = 5; c.onAction(OptimizeAction.Accept)
        assertEquals(listOf(5 to null), seen); assertEquals(5, g.runs.last().getInt("expected_version")); assertTrue(c.state.value.open); assertNotNull(c.state.value.message); assertEquals("run2", c.state.value.run!!.id)
    }
    @Test fun aLocationAddsTravelTimeAndIsKept() = runTest {
        val g = Gateway(); val c = controller(g); c.open(view, OptimizeScreen.OPTIONS)
        c.onAction(OptimizeAction.Locate); c.onAction(OptimizeAction.Located(null)); assertEquals("a denied permission changes nothing", 1, g.runs.size); assertNotNull(c.state.value.message)
        c.onAction(OptimizeAction.Locate); c.onAction(OptimizeAction.Located(GeoPoint(10.0, 106.0))); assertEquals(106.0, g.runs.last().getJSONObject("start_location").getDouble("longitude"), 0.0)
        c.onAction(OptimizeAction.Mode("CONVENIENT")); assertEquals("CONVENIENT", g.runs.last().getString("mode"))
        c.onAction(OptimizeAction.Close); c.open(view, OptimizeScreen.OPTIONS); assertTrue(g.runs.last().has("start_location"))
    }
    @Test fun suggestionsStartUntickedAndOnlyTickedOnesAreAdded() = runTest {
        val g = Gateway(); val seen = mutableListOf<Pair<Int, String?>>(); val c = controller(g, seen); c.open(view, OptimizeScreen.SUGGEST)
        assertEquals(3, g.runs.single().getInt("expected_version")); assertTrue(c.state.value.chosen.isEmpty()); c.onAction(OptimizeAction.Accept); assertTrue(g.accepts.isEmpty())
        c.onAction(OptimizeAction.Toggle("s2")); g.failure = AuthFailure.Network(); c.onAction(OptimizeAction.Accept); assertNotNull(c.state.value.error); g.version = 4; c.onAction(OptimizeAction.Accept)
        assertEquals("a retry keeps its key", 1, g.accepts.map { it.second }.distinct().size); assertEquals("run1", g.accepts.last().first)
        assertEquals("""["s2"]""", JSONObject(g.accepts.last().second.body).getJSONArray("suggestion_ids").toString()); assertFalse(c.state.value.open); assertEquals("Đã thêm 1 món gợi ý.", seen.single().second)
        g.failure = AuthFailure.Http(422, "NO_VALID_OPTIONS", emptyMap(), null); c.open(view, OptimizeScreen.SUGGEST); assertTrue(c.state.value.error!!.startsWith("Chưa có gợi ý"))
    }
    @Test fun apiPathsAndDecoding() = runTest {
        MockWebServer().use { server -> server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
            val api = AuthApi("http://127.0.0.1:${server.port}/api/v1/", true)
            fun basket(place: String, subtotal: String, total: String, matched: Int, missing: String) = """{"selection":{"retailer_id":"$place","store_id":null},"known_subtotal":"$subtotal","total":$total,"is_complete":${missing.isEmpty()},"coverage":{"matched":$matched,"required":2},"missing_item_ids":[$missing],"allocations":[]}"""
            server.enqueue(MockResponse().setBody("""{"data":{"input_version":3,"baskets":[${basket("a", "300", "\"300\"", 2, "")},${basket("b", "250", "\"250\"", 2, "")},${basket("c", "10", "null", 1, "\"i2\"")}],"warnings":[]}}"""))
            val baskets = api.baskets("t", "p1"); assertEquals("an incomplete basket is never the cheapest", BigDecimal("250"), baskets.cheapest); assertNull(baskets.baskets[2].total)
            assertNull(baskets.copy(baskets = baskets.baskets.drop(1)).cheapest); assertEquals("/api/v1/plans/p1/basket-comparisons", server.takeRequest().path)
            val summary = """{"currency":"VND","budget":"200","selected_total":"210","remaining_budget":"-10","is_complete":true,"missing_price_item_ids":[],"over_budget_amount":"10","warnings":[]}"""
            val option = """{"id":"o1","mode":"BALANCED","rank":1,"actions":[{"id":"a1","kind":"REDUCE_QUANTITY","item_id":"i1","quantity":"2","offer_ref":null,"reason":"Giảm","requires_essential_confirmation":false}],
                "allocations":[{"item_id":"i1","offer_ref":null,"store_id":null,"retailer_id":null,"quantity":"2","price_snapshot":null,"subtotal":null}],"budget_summary":$summary,"savings":"-5","store_count":1,"distance_meters":null,"duration_seconds":600.0,"assumptions":["x"],"warnings":[]}"""
            server.enqueue(MockResponse().setResponseCode(202).setBody("""{"data":{"id":"r1","kind":"OPTIMIZATION","resource_id":"p1","status":"SUCCEEDED","input_version":3,"result":{"input_version":3,"options":[$option],"warnings":[]},"error":null,"created_at":"x","expires_at":"y"}}"""))
            val run = api.optimize("t", "p1", PlanMutation("k", "{}", "p1")); assertEquals(BigDecimal("-5"), run.options.single().savings); assertEquals("2", run.options.single().actions.single().quantity!!.value); assertNull(run.options.single().meters)
            server.takeRequest().let { assertEquals("POST /api/v1/plans/p1/optimization-runs", "${it.method} ${it.path}"); assertEquals("k", it.getHeader("Idempotency-Key")) }
            val offer = """{"ref":{"kind":"CATALOG","id":"milk"},"version":"v1","product":null,"store_product_id":null,"retailer_id":"r1","store_id":null,"currency":"VND","price":"30000","source":null,"observed_at":null,
                "price_scope":"RETAILER","freshness":"FRESH","stock_status":"UNKNOWN","confidence":null,"list_price":null,"promotion":null,"unit_price":null,"warnings":[]}"""
            server.enqueue(MockResponse().setResponseCode(202).setBody("""{"data":{"id":"r2","kind":"SUGGESTION","resource_id":"p1","status":"SUCCEEDED","input_version":3,"result":{"input_version":3,"suggestions":[{"id":"s1","offer":$offer,"quantity":"2","priority":"ESSENTIAL","reason":"Đã mua 3 lần","budget_impact":"60000","warnings":[]}],"warnings":[]},"error":null}}"""))
            with(api.suggest("t", "p1", PlanMutation("k2", "{}", "p1"))) { assertEquals("r2", id); assertEquals(BigDecimal("60000"), suggestions.single().impact); assertEquals("milk", suggestions.single().offer.ref.id) }
            server.takeRequest().let { assertEquals("POST /api/v1/plans/p1/suggestion-runs", "${it.method} ${it.path}"); assertEquals("k2", it.getHeader("Idempotency-Key")) }
        }
    }
}
