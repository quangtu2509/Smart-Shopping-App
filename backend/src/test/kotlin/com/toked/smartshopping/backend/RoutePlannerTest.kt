package com.toked.smartshopping.backend

import com.sun.net.httpserver.HttpServer
import com.toked.smartshopping.backend.map.*
import com.toked.smartshopping.backend.shopping.Coordinate
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.net.InetSocketAddress
import kotlin.test.*

/** ROUTE-01 planning rules and the Geoapify wire format, without network or database. */
class RoutePlannerTest {
    private val start = Coordinate(10.0, 106.0)
    private fun place(id: String, lat: Double, distance: Double) = Place(id, "Shop $id", "Addr $id", Coordinate(lat, 106.0), distance)

    /** Matrix cell time = |lat difference| × 1000 seconds, unless the pair is listed as unreachable. */
    private class FakeMap(val found: Map<String, List<Place>>, val unreachable: Set<Pair<Double, Double>> = emptySet(), val routable: Boolean = true,
        val matrixDown: Boolean = false) : MapProvider {
        var matrixCalls = 0; var placeCalls = 0
        // Same contract as GeoapifyClient.places: nearest first, at most `limit`.
        override suspend fun places(name: String, center: Coordinate, radiusMeters: Int, limit: Int) =
            found[name].orEmpty().sortedBy { it.distanceMeters }.take(limit).also { placeCalls++ }
        override suspend fun matrix(sources: List<Coordinate>, targets: List<Coordinate>, mode: String): List<List<Leg?>> {
            matrixCalls++; assertEquals("motorcycle", mode)
            if (matrixDown) throw com.toked.smartshopping.backend.catalog.ProviderFailure(com.toked.smartshopping.backend.catalog.ProviderFailureCode.UNAVAILABLE)
            return sources.map { s -> targets.map { t -> if ((s.latitude to t.latitude) in unreachable) null else Leg(1.0, Math.abs(s.latitude - t.latitude) * 1000) } }
        }
        override suspend fun route(waypoints: List<Coordinate>, mode: String) = if (!routable) null else
            RouteLine(waypoints.zipWithNext { _, _ -> Leg(100.0, 60.0) }, waypoints.map { listOf(it.longitude, it.latitude) }, 100.0 * (waypoints.size - 1), 60.0 * (waypoints.size - 1))
        override suspend fun geocode(query: String, bias: Coordinate?) = emptyList<Address>()
        override suspend fun reverseGeocode(point: Coordinate): Address? = null
    }

    @Test fun picksBranchAndOrderWithLeastTimeAndEndsAtLastStore() = runBlocking {
        // A's nearest-by-distance branch (10.3) is slower overall than 10.1; B sits at 10.2. Best: start→A(10.1)→B(10.2).
        val map = FakeMap(mapOf("A" to listOf(place("a-far", 10.3, 50.0), place("a-near", 10.1, 900.0), place("a-third", 10.5, 999.0)),
            "B" to listOf(place("b", 10.2, 10.0))))
        val route = RoutePlanner(map).plan(start, listOf(StopTarget("ra", "A"), StopTarget("rb", "B")))
        assertEquals(listOf("GEOAPIFY:a-near", "GEOAPIFY:b"), route.stops.map { it.candidate.source })
        assertEquals(3, route.line.geometry.size, "start + two stops, no return to start")
        assertEquals(emptyList(), route.missingRetailerIds)
        assertEquals(1, map.matrixCalls)
    }

    @Test fun nullCellsAreInfeasibleNotZero() = runBlocking {
        // Direct start→10.1 is unreachable, so the order must go through 10.2 first even though it is longer.
        val map = FakeMap(mapOf("A" to listOf(place("a", 10.1, 1.0)), "B" to listOf(place("b", 10.2, 1.0))), unreachable = setOf(10.0 to 10.1))
        val route = RoutePlanner(map).plan(start, listOf(StopTarget("ra", "A"), StopTarget("rb", "B")))
        assertEquals(listOf("rb", "ra"), route.stops.map { it.candidate.retailerId })
    }

    @Test fun estimatesEverySetOfPlacesFromOneMatrix() = runBlocking {
        val map = FakeMap(mapOf("A" to listOf(place("a", 10.1, 1.0)), "B" to listOf(place("b", 10.2, 1.0))), unreachable = setOf(10.0 to 10.2))
        val times = RoutePlanner(map).estimates(start, listOf(StopTarget("ra", "A"), StopTarget("rb", "B"), StopTarget("rc", "C")))
        assertEquals(setOf(setOf("ra"), setOf("ra", "rb")), times.keys, "B alone cannot be reached and C has no branch")
        assertEquals(200.0, times.getValue(setOf("ra", "rb")).durationSeconds, 0.001); assertEquals(1, map.matrixCalls)
    }

    @Test fun missingBranchIsReportedAndAFixedPointIsUsedAsIs() = runBlocking {
        val manual = StopCandidate("rc", null, "C", null, Coordinate(10.4, 106.0), "MANUAL")
        val map = FakeMap(mapOf("A" to listOf(place("a", 10.1, 1.0))))
        val route = RoutePlanner(map).plan(start, listOf(StopTarget("ra", "A"), StopTarget("rb", "B"), StopTarget("rc", "C", manual)))
        assertEquals(listOf("ra", "rc"), route.stops.map { it.candidate.retailerId })
        assertEquals(listOf("rb"), route.missingRetailerIds)
    }

    @Test fun candidatesAreNearestFirstAndChosenStopsSkipTheSearch() = runBlocking {
        val map = FakeMap(mapOf("A" to (1..7).map { place("a$it", 10.0 + it / 100.0, 100.0 * (8 - it)) }))
        val chosen = StopCandidate("rb", null, "B chosen", null, Coordinate(10.2, 106.0), "GEOAPIFY:b9")
        val found = RoutePlanner(map).candidates(start, listOf(StopTarget("ra", "A"), StopTarget("rb", "B", chosen)))
        assertEquals(listOf("GEOAPIFY:a7", "GEOAPIFY:a6", "GEOAPIFY:a5", "GEOAPIFY:a4", "GEOAPIFY:a3"), found[0].map { it.source })
        assertEquals(100.0, found[0].first().distanceMeters)
        assertEquals(listOf(chosen), found[1]); assertEquals(1, map.placeCalls)
        // Every stop chosen by the User: only ordering and routing, no Places search.
        val route = RoutePlanner(map).plan(start, listOf(StopTarget("rb", "B", chosen)))
        assertEquals("GEOAPIFY:b9", route.stops.single().candidate.source); assertEquals(1, map.placeCalls)
    }

    @Test fun nearestStoreIsTheFastestPerChainAndSaysWhenItIsOnlyAStraightLine() = runBlocking {
        val found = mapOf("A" to listOf(place("a-near", 10.3, 50.0), place("a-fast", 10.1, 900.0)), "B" to listOf(place("b", 10.2, 10.0)))
        val targets = listOf(StopTarget("ra", "A"), StopTarget("rb", "B"), StopTarget("rc", "C"))
        val map = FakeMap(found, unreachable = setOf(10.0 to 10.2))
        val (a, b, c) = RoutePlanner(map).nearest(start, targets)
        assertEquals("GEOAPIFY:a-fast", a!!.candidate.source, "road time decides, not the straight distance"); assertEquals(100.0, a.leg!!.durationSeconds, 0.001)
        assertNull(b!!.leg); assertEquals(22_239.0, b.distanceMeters, 50.0, "0.2 degrees of latitude"); assertNull(c)
        assertEquals(1, map.matrixCalls); assertEquals(4, map.placeCalls, "only the empty chain is searched wider")
        val down = RoutePlanner(FakeMap(found, matrixDown = true)).nearest(start, targets.take(1)).single()!!
        assertEquals("GEOAPIFY:a-fast", down.candidate.source); assertNull(down.leg)
    }

    @Test fun nothingFoundOrNoPathFailsWithoutAFakeRoute() = runBlocking {
        val none = assertFailsWith<RouteUnavailable> { RoutePlanner(FakeMap(emptyMap())).plan(start, listOf(StopTarget("ra", "A"))) }
        assertEquals("NO_STORE_FOUND", none.code); assertEquals(listOf("ra"), none.missingRetailerIds)
        val blocked = assertFailsWith<RouteUnavailable> {
            RoutePlanner(FakeMap(mapOf("A" to listOf(place("a", 10.1, 1.0))), unreachable = setOf(10.0 to 10.1))).plan(start, listOf(StopTarget("ra", "A")))
        }
        assertEquals("ROUTE_UNAVAILABLE", blocked.code)
        val noLine = assertFailsWith<RouteUnavailable> { RoutePlanner(FakeMap(mapOf("A" to listOf(place("a", 10.1, 1.0))), routable = false)).plan(start, listOf(StopTarget("ra", "A"))) }
        assertEquals("ROUTE_UNAVAILABLE", noLine.code)
    }

    @Test fun geoapifyClientReadsPlacesMatrixAndRouting() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val seen = mutableListOf<String>()
        fun reply(path: String, body: String) = server.createContext(path) { exchange ->
            seen += "${exchange.requestMethod} ${exchange.requestURI.path} ${exchange.requestURI.rawQuery.orEmpty()} ${exchange.requestBody.readAllBytes().decodeToString()}"
            val bytes = body.toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(200, bytes.size.toLong()); exchange.responseBody.use { it.write(bytes) }
        }
        reply("/v2/places", """{"type":"FeatureCollection","features":[{"type":"Feature","properties":{"name":"WinMart+","lat":10.77,"lon":106.70,
            "formatted":"1 Lê Lợi","place_id":"p1","distance":337},"geometry":{"type":"Point","coordinates":[106.70,10.77]}},{"properties":{"name":"no coords"}}]}""")
        reply("/v1/routematrix", """{"sources_to_targets":[[{"distance":1200,"time":180,"source_index":0,"target_index":0},{"distance":null,"time":null},{"distance":2500,"time":150}]]}""")
        reply("/v1/routing", """{"features":[{"type":"Feature","properties":{"distance":2500,"time":150,"legs":[{"distance":2500,"time":150}]},
            "geometry":{"type":"MultiLineString","coordinates":[[[106.70,10.77],[106.71,10.78]],[[106.72,10.79]]]}}]}""")
        reply("/v1/geocode/search", """{"type":"FeatureCollection","features":[{"properties":{"formatted":"1 Võ Văn Ngân, Thủ Đức","lat":10.85,"lon":106.77,"place_id":"g1","rank":{"confidence":0.9}}},{"properties":{"formatted":"no coords"}}]}""")
        reply("/v1/geocode/reverse", """{"features":[]}""")
        server.start()
        try {
            GeoapifyClient(GeoapifyConfig.fixture("http://127.0.0.1:${server.address.port}")).use { client ->
                val places = client.places("WinMart", Coordinate(10.776, 106.7), 10000, 5)
                assertEquals(listOf(Place("p1", "WinMart+", "1 Lê Lợi", Coordinate(10.77, 106.70), 337.0)), places, "features without coordinates are skipped")
                assertEquals(listOf(listOf(Leg(1200.0, 180.0), null, Leg(2500.0, 300.0))), client.matrix(listOf(Coordinate(1.0, 2.0)), listOf(Coordinate(3.0, 4.0), Coordinate(5.0, 6.0), Coordinate(7.0, 8.0)), "motorcycle"),
                    "slower legs keep the provider time; faster ones are held to 30 km/h")
                val line = client.route(listOf(Coordinate(10.77, 106.70), Coordinate(10.79, 106.72)), "motorcycle")!!
                assertEquals(listOf(listOf(106.70, 10.77), listOf(106.71, 10.78), listOf(106.72, 10.79)), line.geometry)
                assertEquals(listOf(Address("1 Võ Văn Ngân, Thủ Đức", Coordinate(10.85, 106.77), "g1", 0.9)), client.geocode("võ văn ngân", Coordinate(10.8, 106.7)))
                assertNull(client.reverseGeocode(Coordinate(10.8, 106.7)))
                assertEquals(300.0, line.durationSeconds, 0.001); assertEquals(300.0, line.legs.single().durationSeconds, 0.001)
            }
            assertTrue(seen[0].contains("filter=circle%3A106.7%2C10.776%2C10000") && seen[0].contains("name=WinMart") && seen[0].contains("limit=500"), "limit is applied before the name filter, so ask for the maximum: ${seen[0]}")
            assertTrue(seen[1].startsWith("POST /v1/routematrix") && seen[1].contains(""""location":[2.0,1.0]"""), "matrix points are [lon, lat]")
            assertTrue(seen[2].contains("waypoints=10.77%2C106.7%7C10.79%2C106.72") && seen[2].contains("mode=motorcycle"), seen[2])
            assertTrue(seen[3].contains("bias=proximity%3A106.7%2C10.8") && seen[3].contains("filter=countrycode%3Avn"), seen[3])
        } finally { server.stop(0) }
    }

    @Test fun configRefusesPlainHttpOutsideFixtures() {
        assertNull(GeoapifyConfig.fromEnvironment(emptyMap()))
        assertFailsWith<IllegalArgumentException> { GeoapifyConfig.fromEnvironment(mapOf("GEOAPIFY_API_KEY" to "bad key!")) }
        assertEquals("GeoapifyConfig(credentials=redacted)", GeoapifyConfig.fromEnvironment(mapOf("GEOAPIFY_API_KEY" to "abc123")).toString())
    }
}
