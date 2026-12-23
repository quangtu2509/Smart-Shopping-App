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

/** MAP-02: exploring without a Plan, with a fake gateway; the API contract with MockWebServer. */
@OptIn(ExperimentalCoroutinesApi::class)
class MapControllerTest {
    private val start = GeoPoint(10.776, 106.7)
    private class Gateway : PlanGateway {
        val nearest = mutableListOf<List<String>>(); val areas = mutableListOf<Pair<MapArea, List<String>>>()
        var stores = listOf(PlanStore("s1", "r1", "WinMart Lê Lợi", "1 Lê Lợi", false, GeoPoint(10.77, 106.7)), PlanStore("none", "r1", "Không tọa độ", null, false))
        var failure: Exception? = null
        override suspend fun planMaxStores() = 3
        override suspend fun planReferences(kind: String, cursor: String?) = PlanReferencePage((1..4).map { PlanReference("r$it", "Chuỗi $it", "ACTIVE") } + PlanReference("old", "Cũ", "INACTIVE"), null)
        override suspend fun planStores(retailerId: String?, query: String, cursor: String?) = PlanStorePage(emptyList(), null, emptyList(), emptyList())
        override suspend fun planStore(id: String) = stores.first()
        override suspend fun plans(cursor: String?) = PlanPage(emptyList(), null)
        override suspend fun plan(id: String) = samplePlan()
        override suspend fun savePlan(mutation: PlanMutation) = samplePlan()
        override suspend fun geocode(query: String, bias: GeoPoint?) = listOf(AddressOption("2 Hải Triều, Quận 1", GeoPoint(10.771, 106.704)))
        override suspend fun nearestStores(start: GeoPoint, retailerIds: List<String>): List<NearestStore> {
            nearest += retailerIds; failure?.let { throw it }
            return retailerIds.map { if (it == "r1") NearestStore(it, stores.first(), 900.0, 180.0, "ROUTED") else NearestStore(it, null, null, null, "UNAVAILABLE") }
        }
        override suspend fun mapStores(area: MapArea, retailerIds: List<String>): PlanStorePage { areas += area to retailerIds; failure?.let { throw it }; return PlanStorePage(stores, null, emptyList(), emptyList()) }
    }
    private fun TestScope.controller(g: Gateway, ended: () -> Unit = {}) = MapController(g, backgroundScope + UnconfinedTestDispatcher(testScheduler), ended)

    @Test fun nearestBranchPerChainAndAFourthChainAsksToDropOne() = runTest {
        val g = Gateway(); val c = controller(g)
        c.onAction(MapAction.Open); assertTrue(c.state.value.locating); assertEquals(4, c.state.value.retailers.size)
        c.onAction(MapAction.Retailer("r1")); assertTrue("no start yet, nothing to ask", g.nearest.isEmpty())
        c.onAction(MapAction.Located(start)); assertEquals(listOf(listOf("r1")), g.nearest)
        c.onAction(MapAction.Retailer("r2")); c.onAction(MapAction.Retailer("r3"))
        assertEquals(listOf("r1", "r2", "r3"), g.nearest.last())
        assertEquals("a chain without a branch is still reported", listOf("ROUTED", "UNAVAILABLE", "UNAVAILABLE"), c.state.value.nearest.map { it.kind })
        val before = c.state.value.nearest
        c.onAction(MapAction.Retailer("r4"))
        assertEquals(listOf("r1", "r2", "r3"), c.state.value.picked); assertTrue(c.state.value.message!!.contains("Bỏ bớt một chuỗi")); assertEquals(before, c.state.value.nearest)
        c.onAction(MapAction.Retailer("r3")); c.onAction(MapAction.Retailer("r4")); assertEquals(listOf("r1", "r2", "r4"), c.state.value.picked)
        assertTrue("picking chains never runs an area search", g.areas.isEmpty())
        c.onAction(MapAction.Select("s1")); assertEquals("WinMart Lê Lợi", c.state.value.chosen!!.name)
    }

    @Test fun areaSearchReportsMissingChainsAndWiderDoublesTheArea() = runTest {
        val g = Gateway(); val c = controller(g)
        c.onAction(MapAction.Open); c.onAction(MapAction.Located(null))
        assertFalse(c.state.value.locating); assertNotNull("denied location still leaves a way on", c.state.value.message)
        c.onAction(MapAction.Tap(start)); assertEquals("without chains only stored stores are read", emptyList<String>(), g.areas.single().second)
        c.onAction(MapAction.Retailer("r1")); c.onAction(MapAction.Retailer("r2"))
        c.onAction(MapAction.Moved(MapArea(106.0, 10.0, 106.2, 10.4))); c.onAction(MapAction.SearchArea)
        assertEquals(MapArea(106.0, 10.0, 106.2, 10.4) to listOf("r1", "r2"), g.areas.last())
        assertEquals(listOf("r2"), c.state.value.missingInArea)
        assertEquals("a store without coordinates cannot be on the map", listOf("s1"), c.state.value.stores.map { it.id })
        val fits = c.state.value.fitSeq; c.onAction(MapAction.SearchWider)
        with(g.areas.last().first) { assertEquals(0.4, east - west, 1e-9); assertEquals(0.8, north - south, 1e-9) }
        assertEquals("the camera follows the wider area", fits + 1, c.state.value.fitSeq)
    }

    @Test fun addressBecomesTheStartAndFailuresCanBeRetried() = runTest {
        val g = Gateway(); val c = controller(g)
        c.onAction(MapAction.Open); c.onAction(MapAction.Retailer("r1"))
        c.onAction(MapAction.Query("hải triều")); c.onAction(MapAction.SearchAddress); assertEquals(1, c.state.value.addresses!!.size)
        g.failure = AuthFailure.Http(503, "MAP_PROVIDER_UNAVAILABLE", emptyMap(), null)
        c.onAction(MapAction.ChooseAddress(0))
        assertEquals(GeoPoint(10.771, 106.704), c.state.value.start); assertNull(c.state.value.addresses); assertNotNull(c.state.value.error)
        c.onAction(MapAction.Located(GeoPoint(1.0, 1.0))); assertEquals("a late GPS fix does not replace the address", GeoPoint(10.771, 106.704), c.state.value.start)
        g.failure = null; c.onAction(MapAction.Retry)
        assertNull(c.state.value.error); assertEquals("s1", c.state.value.nearest.single().store!!.id)
        var ended = 0; val other = controller(g) { ended++ }; g.failure = AuthFailure.SessionEnded()
        other.onAction(MapAction.Tap(start)); assertEquals(1, ended); assertEquals(MapUiState(), other.state.value)
    }

    @Test fun apiSendsTheAreaAndDecodesStoresAddressesAndNearest() = runTest {
        val server = MockWebServer(); server.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        try {
            val api = AuthApi(server.url("/api/v1/").newBuilder().host("127.0.0.1").build().toString(), allowLocalHttp = true)
            fun reply(data: String) = server.enqueue(MockResponse().setBody("""{"data":$data}"""))
            val store = """{"id":"geoapify:p1","version":2,"retailer_id":"r1","name":"WinMart","address":null,"location":{"latitude":10.77,"longitude":106.7},"source":"OSM","visibility":"PUBLIC"}"""
            reply("""{"map":{"status":"PARTIAL","stores":[$store],"warnings":[{"code":"AREA_TOO_LARGE","message":"Khu vực quá rộng."}],"attribution":[{"text":"© OpenStreetMap contributors"}]},"next_cursor":null}""")
            val page = api.mapStores("access", MapArea(106.0, 10.0, 106.2, 10.4), listOf("r1", "r2"))
            server.takeRequest().requestUrl!!.let { assertEquals("/api/v1/map/stores", it.encodedPath); assertEquals("106.0,10.0,106.2,10.4", it.queryParameter("bbox")); assertEquals("r1,r2", it.queryParameter("retailer_ids")) }
            assertEquals(GeoPoint(10.77, 106.7), page.items.single().location); assertEquals(2, page.items.single().version); assertEquals(listOf("Khu vực quá rộng."), page.warnings)

            reply("""{"results":[{"formatted_address":"2 Hải Triều","location":{"latitude":10.771,"longitude":106.704},"place_id":"x","confidence":0.9}],"attribution":[]}""")
            assertEquals(listOf(AddressOption("2 Hải Triều", GeoPoint(10.771, 106.704))), api.geocode("access", "hải triều", start))
            server.takeRequest().let { assertEquals("POST", it.method); assertEquals(10.776, JSONObject(it.body.readUtf8()).getJSONObject("bias").getDouble("latitude"), 0.0) }

            reply("""{"retailer_results":[{"retailer_id":"r1","store":$store,"distance_meters":900.0,"duration_seconds":null,"estimate_kind":"STRAIGHT_LINE"},
                {"retailer_id":"r2","store":null,"distance_meters":null,"duration_seconds":null,"estimate_kind":"UNAVAILABLE"}],"warnings":[],"attribution":[]}""")
            val near = api.nearestStores("access", start, listOf("r1", "r2"))
            assertEquals(listOf("STRAIGHT_LINE", "UNAVAILABLE"), near.map { it.kind }); assertNull(near[0].seconds); assertNull(near[1].store)
            reply("""{"retailer_results":[{"retailer_id":"r1","store":null,"distance_meters":1.0,"duration_seconds":1.0,"estimate_kind":"ROUTED"}],"warnings":[],"attribution":[]}""")
            assertThrows("a routed result needs its store", AuthFailure.InvalidResponse::class.java) { runBlocking { api.nearestStores("access", start, listOf("r1")) } }
        } finally { server.shutdown() }
    }
}
