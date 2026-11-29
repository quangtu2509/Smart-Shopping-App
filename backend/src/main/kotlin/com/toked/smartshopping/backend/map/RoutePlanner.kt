package com.toked.smartshopping.backend.map

import com.toked.smartshopping.backend.shopping.Coordinate

/** One place to buy from. `fixed` is a known branch (Plan store or a point the User placed); otherwise branches are searched by name. */
data class StopTarget(val retailerId: String, val name: String, val fixed: StopCandidate? = null)
data class StopCandidate(val retailerId: String, val storeId: String?, val name: String, val address: String?, val location: Coordinate, val source: String,
    val distanceMeters: Double? = null)
data class PlannedStop(val candidate: StopCandidate, val leg: Leg)
data class PlannedRoute(val stops: List<PlannedStop>, val line: RouteLine, val missingRetailerIds: List<String>)
class RouteUnavailable(val code: String, val missingRetailerIds: List<String>) : RuntimeException(code)

/**
 * ROUTE-01 (ADR-0004, BR-73–79A): pick one branch per retailer and the visiting order with the smallest estimated time from the
 * start, ending at the last store (no return, unlike Geoapify optimize_stops). A null matrix cell makes that order infeasible.
 */
class RoutePlanner(private val provider: MapProvider, private val mode: String = "motorcycle",
    private val radiusMeters: Int = 10_000, private val candidatesPerRetailer: Int = 2) {

    /** Branches near the start, nearest first; a fixed target (Plan branch or the User's choice) is its only candidate. */
    suspend fun candidates(start: Coordinate, targets: List<StopTarget>, radius: Int = radiusMeters, perRetailer: Int = 5): List<List<StopCandidate>> =
        targets.map { target ->
            target.fixed?.let(::listOf) ?: provider.places(target.name, start, radius, perRetailer)
                .map { StopCandidate(target.retailerId, null, it.name, it.address, it.location, "GEOAPIFY:${it.id}", it.distanceMeters) }
        }

    suspend fun plan(start: Coordinate, targets: List<StopTarget>): PlannedRoute {
        require(targets.size in 1..3)
        val options = candidates(start, targets, perRetailer = candidatesPerRetailer)
        val missing = targets.zip(options).filter { it.second.isEmpty() }.map { it.first.retailerId }
        val groups = options.filter { it.isNotEmpty() }
        if (groups.isEmpty()) throw RouteUnavailable("NO_STORE_FOUND", missing)

        val points = groups.flatten()
        // Row 0 is the start; row i+1 / column i is points[i].
        val locations = points.map { it.location }
        val matrix = provider.matrix(listOf(start) + locations, locations, mode)
        var best: Pair<List<StopCandidate>, Double>? = null
        for (choice in choices(groups)) for (order in permutations(choice)) {
            var from = 0; var total = 0.0
            val feasible = order.all { stop ->
                val to = points.indexOf(stop)
                val leg = matrix[from][to] ?: return@all false
                total += leg.durationSeconds; from = to + 1; true
            }
            if (feasible && (best == null || total < best.second)) best = order to total
        }
        val order = best?.first ?: throw RouteUnavailable("ROUTE_UNAVAILABLE", missing)
        val line = provider.route(listOf(start) + order.map { it.location }, mode) ?: throw RouteUnavailable("ROUTE_UNAVAILABLE", missing)
        return PlannedRoute(order.zip(line.legs) { stop, leg -> PlannedStop(stop, leg) }, line, missing)
    }

    private fun choices(groups: List<List<StopCandidate>>): List<List<StopCandidate>> =
        groups.fold(listOf(emptyList())) { acc, group -> acc.flatMap { prefix -> group.map { prefix + it } } }

    private fun <T> permutations(values: List<T>): List<List<T>> =
        if (values.size <= 1) listOf(values) else values.flatMap { head -> permutations(values - head).map { listOf(head) + it } }
}
