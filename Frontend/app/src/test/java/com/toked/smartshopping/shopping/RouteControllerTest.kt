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

/** MAP-01 + ROUTE-01 on the client: controller rules with a fake gateway, API contract with MockWebServer. */
@OptIn(ExperimentalCoroutinesApi::class)
class RouteControllerTest {
    private fun finalized() = samplePlan(version = 5).let { it.copy(plan = it.plan.copy(status = PlanState.FINALIZED, revision = 1), currentFinalizedRevision = 1) }
    private val stop = RouteStop("st1", 1, "r1", "WinMart+", "1 Lê Lợi", GeoPoint(10.77, 106.70), "GEOAPIFY:p1", 900.0, 180.0)
    private fun route(status: String = "READY") = ShoppingRoute("route-1", status, listOf(stop), listOf(GeoPoint(10.776, 106.7), GeoPoint(10.77, 106.70)),
        900.0, 180.0, emptyList(), emptyList(), listOf("© OpenStreetMap contributors"))
    private val near = BranchCandidate("p-near", "WinMart+ Lê Lợi", "1 Lê Lợi", GeoPoint(10.77, 106.70), 300.0, "GEOAPIFY")
    private val far = BranchCandidate("p-far", "WinMart Nguyễn Huệ", null, GeoPoint(10.78, 106.71), 900.0, "GEOAPIFY")
    private fun branches(radius: Int = RouteUiState.NEAR, wideFound: Boolean = false) = RouteCandidates(listOf(
        RetailerBranches("r1", "WinMart", listOf(near, far)),
        RetailerBranches("r2", "Emart", if (wideFound) listOf(BranchCandidate("p-e", "Emart Gò Vấp", null, GeoPoint(10.83, 106.68), 12000.0, "GEOAPIFY")) else emptyList()),
    ), radius, listOf("© OpenStreetMap contributors"))
    private class Gateway(val results: ArrayDeque<Any>, var candidates: (Int) -> RouteCandidates) : PlanGateway {
        val sent = mutableListOf<PlanMutation>(); val searches = mutableListOf<Pair<GeoPoint, Int>>()
        override suspend fun planMaxStores() = 3
        override suspend fun planReferences(kind: String, cursor: String?) = PlanReferencePage(emptyList(), null)
        override suspend fun planStores(retailerId: String?, query: String, cursor: String?) = PlanStorePage(emptyList(), null, emptyList(), emptyList())
        override suspend fun planStore(id: String) = PlanStore(id, "r1", "Store", null, false)
        override suspend fun plans(cursor: String?) = PlanPage(emptyList(), null)
        override suspend fun plan(id: String) = samplePlan()
        override suspend fun savePlan(mutation: PlanMutation) = samplePlan()
        override suspend fun routeCandidates(planId: String, start: GeoPoint, radius: Int): RouteCandidates { searches += start to radius; return candidates(radius) }
        override suspend fun createRoute(planId: String, mutation: PlanMutation): RouteRun {
            sent += mutation
            return when (val next = results.removeFirst()) { is Exception -> throw next; else -> next as RouteRun }
        }
    }
    private class Calls { val started = mutableListOf<Pair<String, String>>(); var ended = 0 }
    private fun TestScope.controller(g: Gateway, calls: Calls = Calls()) =
        RouteController(g, backgroundScope + UnconfinedTestDispatcher(testScheduler), { view, id -> calls.started += view.plan.id to id }, { calls.ended++ })

    @Test fun nearestBranchIsPreselectedAndTheUserCanChangeItThenStartShopping() = runTest {
        val g = Gateway(ArrayDeque(listOf(RouteRun("run-1", "SUCCEEDED", route(), null, null, emptyList())))) { branches(it) }
        val calls = Calls(); val c = controller(g, calls)
        c.open(samplePlan()); assertFalse("only a finalized Plan has a route", c.state.value.open)
        c.open(finalized()); assertTrue(c.state.value.locating)
        c.onAction(RouteAction.Compute); assertTrue(g.sent.isEmpty()); assertEquals("Chọn điểm xuất phát trước.", c.state.value.error)

        c.onAction(RouteAction.Located(GeoPoint(10.776, 106.7)))
        assertEquals(listOf(GeoPoint(10.776, 106.7) to RouteUiState.NEAR), g.searches)
        assertEquals(near, c.state.value.chosen["r1"]); assertNull("no branch found, nothing chosen", c.state.value.chosen["r2"])
        val keyBefore = c.state.value.key
        c.onAction(RouteAction.ChooseBranch("r1", 1))
        assertEquals(far, c.state.value.chosen["r1"]); assertNotEquals("a new choice is a new request", keyBefore, c.state.value.key)
        c.onAction(RouteAction.ChooseBranch("r1", 9)); assertEquals(far, c.state.value.chosen["r1"])

        c.onAction(RouteAction.Compute)
        val body = JSONObject(g.sent.single().body)
        assertEquals(5, body.getInt("expected_version")); assertEquals("motorcycle", body.getString("travel_mode"))
        val stop = body.getJSONArray("manual_stops").getJSONObject(0)
        assertEquals("r1", stop.getString("retailer_id")); assertEquals("p-far", stop.getString("place_id")); assertEquals("WinMart Nguyễn Huệ", stop.getString("name"))
        assertEquals(106.71, stop.getJSONObject("location").getDouble("longitude"), 0.0)
        assertEquals(1, body.getJSONArray("manual_stops").length())

        c.onAction(RouteAction.StartShopping)
        assertEquals(listOf("plan-one" to "route-1"), calls.started); assertFalse(c.state.value.open)
    }

    @Test fun wideSearchSkipAndPlacedPointAreSent() = runTest {
        val g = Gateway(ArrayDeque(listOf(RouteRun("r", "SUCCEEDED", route(), null, null, emptyList())))) { branches(it, wideFound = it == RouteUiState.WIDE) }
        val c = controller(g)
        c.open(finalized()); c.onAction(RouteAction.Tap(GeoPoint(10.776, 106.7)))
        c.onAction(RouteAction.SearchWider)
        assertEquals(RouteUiState.WIDE, g.searches.last().second); assertEquals("p-e", c.state.value.chosen["r2"]?.placeId)
        c.onAction(RouteAction.SearchWider); assertEquals("already wide", 2, g.searches.size)

        // The User places Emart by hand instead; a reload keeps that point.
        c.onAction(RouteAction.Place("r2")); assertEquals("r2", c.state.value.placing)
        c.onAction(RouteAction.Tap(GeoPoint(10.8, 106.65)))
        assertNull(c.state.value.placing); assertEquals("MANUAL", c.state.value.chosen["r2"]?.source)
        assertEquals("tapping to place does not move the start", GeoPoint(10.776, 106.7), c.state.value.start)

        c.onAction(RouteAction.Skip("r1")); assertEquals(setOf("r1"), c.state.value.skipped)
        c.onAction(RouteAction.Skip("r2")); assertEquals("the last retailer cannot be skipped", setOf("r1"), c.state.value.skipped)
        c.onAction(RouteAction.Compute)
        val body = JSONObject(g.sent.single().body)
        assertEquals("r1", body.getJSONArray("skipped_retailer_ids").getString(0))
        val manual = body.getJSONArray("manual_stops").getJSONObject(0)
        assertEquals("r2", manual.getString("retailer_id")); assertFalse("a placed point has no provider id", manual.has("place_id"))

        c.onAction(RouteAction.Unskip("r1")); assertTrue(c.state.value.skipped.isEmpty()); assertNull("input changed, run is stale", c.state.value.run)
        c.onAction(RouteAction.Focus("r1"))
        assertEquals(near.location, c.state.value.focus); assertEquals(1, c.state.value.focusSeq)
    }

    @Test fun lateGpsDoesNotOverrideAChosenPointAndErrorsKeepTheKeyForRetry() = runTest {
        val g = Gateway(ArrayDeque(listOf(java.io.IOException("offline"), AuthFailure.Http(503, "MAP_PROVIDER_UNCONFIGURED", emptyMap(), null)))) { branches(it) }
        val c = controller(g)
        c.open(finalized())
        c.onAction(RouteAction.Tap(GeoPoint(10.8, 106.6)))
        c.onAction(RouteAction.Located(GeoPoint(1.0, 1.0)))
        assertEquals(GeoPoint(10.8, 106.6), c.state.value.start); assertEquals(1, g.searches.size)
        c.onAction(RouteAction.Compute)
        assertTrue(c.state.value.error!!.contains("gửi lại")); assertFalse(c.state.value.busy)
        c.onAction(RouteAction.Compute)
        assertEquals("an unconfirmed request is resent with the same key", g.sent[0].key, g.sent[1].key)
        assertTrue(c.state.value.error!!.contains("chưa cấu hình dịch vụ bản đồ"))
        c.onAction(RouteAction.StartShopping); assertTrue("no READY route, nothing starts", c.state.value.open)
    }

    @Test fun gpsDeniedAsksForAPointOnTheMapAndBranchErrorsAreShown() = runTest {
        val g = Gateway(ArrayDeque()) { throw AuthFailure.Http(503, "MAP_PROVIDER_UNAVAILABLE", emptyMap(), null) }
        val c = controller(g)
        c.open(finalized())
        c.onAction(RouteAction.Located(null))
        assertFalse(c.state.value.locating); assertNull(c.state.value.start)
        assertTrue(c.state.value.error!!.contains("Chạm lên bản đồ"))
        c.onAction(RouteAction.Tap(GeoPoint(10.8, 106.6)))
        assertFalse(c.state.value.loadingBranches); assertTrue(c.state.value.error!!.contains("Dịch vụ bản đồ đang lỗi"))
    }

    @Test fun candidatesDecodeFromTheApi() = runTest {
        val server = MockWebServer(); server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        try {
            val api = AuthApi(server.url("/api/v1/").newBuilder().host("127.0.0.1").build().toString(), allowLocalHttp = true)
            server.enqueue(MockResponse().setBody("""{"data":{"retailers":[{"retailer_id":"r1","name":"WinMart","candidates":[{"place_id":"p1","store_id":null,
                "name":"WinMart+","address":null,"location":{"latitude":10.77,"longitude":106.7},"distance_meters":337.0,"source":"GEOAPIFY"}]},
                {"retailer_id":"r2","name":"Emart","candidates":[]}],"radius_meters":25000,
                "attribution":[{"text":"© OpenStreetMap contributors","url":"https://www.openstreetmap.org/copyright"}]}}"""))
            val found = api.routeCandidates("access", "p1", GeoPoint(10.776, 106.7), 25000)
            val request = server.takeRequest().requestUrl!!
            assertEquals("/api/v1/plans/p1/route-candidates", request.encodedPath); assertEquals("25000", request.queryParameter("radius_m"))
            assertEquals("10.776", request.queryParameter("latitude"))
            assertEquals(337.0, found.retailers[0].candidates.single().distanceMeters!!, 0.0); assertTrue(found.retailers[1].candidates.isEmpty())
            assertEquals(25000, found.radiusMeters)
        } finally { server.shutdown() }
    }

    private val routeJson = """{"id":"route-1","plan_id":"p1","plan_revision":1,"status":"ACTIVE","travel_mode":"motorcycle",
        "start_location":{"latitude":10.776,"longitude":106.7},"stops":[{"id":"st1","sequence":1,"retailer_id":"r1","store_id":null,"name":"WinMart+",
        "address":"1 Lê Lợi","location":{"latitude":10.77,"longitude":106.70},"source":"GEOAPIFY:p1","leg_distance_meters":900.0,"leg_duration_seconds":180.0}],
        "geometry":[[106.7,10.776],[106.70,10.77]],"distance_meters":900.0,"duration_seconds":180.0,"missing_retailer_ids":[],
        "warnings":[{"code":"ESTIMATED_TIME","message":"Thời gian là ước lượng.","affected_ids":[]}],
        "attribution":[{"text":"© OpenStreetMap contributors","url":"https://www.openstreetmap.org/copyright"}],"created_at":"2026-11-27T03:00:00.000Z"}"""

    @Test fun apiPostsRouteRunsAndDecodesGeometryAsLatLng() = runTest {
        val server = MockWebServer(); server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        try {
            val api = AuthApi(server.url("/api/v1/").newBuilder().host("127.0.0.1").build().toString(), allowLocalHttp = true)
            server.enqueue(MockResponse().setResponseCode(202).setBody("""{"data":{"id":"route-1","kind":"ROUTE","resource_id":"p1","status":"SUCCEEDED","input_version":5,
                "result":${routeJson.replace("\"ACTIVE\"", "\"READY\"")},"error":null,"missing_retailer_ids":[],"created_at":"x","expires_at":"y"}}"""))
            val run = api.createRoute("access", "p1", PlanMutation("route-key", "{}"))
            server.takeRequest().let { assertEquals("POST", it.method); assertEquals("/api/v1/plans/p1/route-runs", it.path); assertEquals("route-key", it.getHeader("Idempotency-Key")) }
            assertEquals("READY", run.route!!.status)
            assertEquals(GeoPoint(10.776, 106.7), run.route!!.geometry.first())
            assertEquals(listOf("Thời gian là ước lượng."), run.route!!.warnings)

            server.enqueue(MockResponse().setResponseCode(202).setBody("""{"data":{"id":"run-2","kind":"ROUTE","resource_id":"p1","status":"FAILED","input_version":5,"result":null,
                "error":{"code":"NO_STORE_FOUND","message":"Không tìm thấy."},"missing_retailer_ids":["r1"],"created_at":"x","expires_at":"y"}}"""))
            val failed = api.createRoute("access", "p1", PlanMutation("k2", "{}")); server.takeRequest()
            assertNull(failed.route); assertEquals("NO_STORE_FOUND", failed.errorCode); assertEquals(listOf("r1"), failed.missingRetailerIds)

            server.enqueue(MockResponse().setResponseCode(202).setBody("""{"data":{"id":"bad","kind":"ROUTE","resource_id":"p1","status":"SUCCEEDED","input_version":5,
                "result":null,"error":null,"missing_retailer_ids":[],"created_at":"x","expires_at":"y"}}"""))
            assertThrows(AuthFailure.InvalidResponse::class.java) { runBlocking { api.createRoute("access", "p1", PlanMutation("k3", "{}")) } }
        } finally { server.shutdown() }
    }

    @Test fun sessionCarriesItsActiveRoute() {
        val raw = """{"data":{"id":"s1","version":1,"plan_id":"p1","plan_revision":1,"status":"IN_PROGRESS","items":[],"active_route":$routeJson,
            "active_budget":{"currency":"VND","budget":"500000","selected_total":"0","remaining_budget":"500000","is_complete":true,"missing_price_item_ids":[],
            "over_budget_amount":"0","warnings":[]},"purchased_total":"0","purchased_total_complete":true,"missing_purchased_price_item_ids":[],"history_id":null,"warnings":[]}}"""
        val session = PlanDecoders.session(raw)
        assertEquals("ACTIVE", session.route!!.status); assertEquals("WinMart+", session.route!!.stops.single().name)
    }

    @Test fun googleMapsLinkVisitsStopsInRouteOrderByMotorbike() {
        val second = stop.copy(id = "st2", sequence = 2, location = GeoPoint(10.8, 106.65))
        val url = googleMapsDirectionsUrl(route().copy(stops = listOf(second, stop)))
        assertEquals("https://www.google.com/maps/dir/?api=1&destination=10.8,106.65&waypoints=10.77,106.7&travelmode=two-wheeler", url)
        assertEquals("https://www.google.com/maps/dir/?api=1&destination=10.77,106.7&travelmode=two-wheeler", googleMapsDirectionsUrl(route()))
        assertEquals("one store when the route failed", "https://www.google.com/maps/dir/?api=1&destination=10.8,106.65&travelmode=two-wheeler", googleMapsDirectionsUrl(listOf(second.location)))
    }

    @Test fun locationAsksFusedFirstThenFallsBackWithoutDisabledProviders() {
        val all: (String) -> Boolean = { true }
        assertEquals(listOf("fused", "network", "gps"), locationProviders(31, fine = true, enabled = all))
        assertEquals(listOf("network", "gps"), locationProviders(30, fine = true, enabled = all))
        assertEquals(listOf("fused", "network"), locationProviders(34, fine = false, enabled = all))
        assertEquals(listOf("fused", "gps"), locationProviders(34, fine = true) { it != "network" })
        assertEquals(emptyList<String>(), locationProviders(34, fine = true) { false })
    }
}
