package com.toked.smartshopping.backend.map

import com.toked.smartshopping.backend.shopping.Coordinate

/** One place to buy from. `fixed` is a known branch (Plan store or a point the User placed); otherwise branches are searched by name. */
data class StopTarget(val retailerId: String, val name: String, val fixed: StopCandidate? = null)
data class StopCandidate(val retailerId: String, val storeId: String?, val name: String, val address: String?, val location: Coordinate, val source: String,
    val distanceMeters: Double? = null)
data class PlannedStop(val candidate: StopCandidate, val leg: Leg)
data class PlannedRoute(val stops: List<PlannedStop>, val line: RouteLine, val missingRetailerIds: List<String>)
/** MAP-02. `leg` is null when no road time is known; `distanceMeters` is then a straight line and must be labelled so. */
data class NearestStop(val candidate: StopCandidate, val leg: Leg?, val distanceMeters: Double)
class RouteUnavailable(val code: String, val missingRetailerIds: List<String>) : RuntimeException(code)

/** Straight-line metres (haversine). */
internal fun Coordinate.metersTo(other: Coordinate): Double {
    val lat = Math.toRadians(other.latitude - latitude) / 2; val lon = Math.toRadians(other.longitude - longitude) / 2
    val h = Math.sin(lat).let { it * it } + Math.cos(Math.toRadians(latitude)) * Math.cos(Math.toRadians(other.latitude)) * Math.sin(lon).let { it * it }
    return 2 * 6_371_000 * Math.asin(Math.sqrt(h))
}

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

    /** MAP-02 (BR-69): each retailer's branch with the shortest road time, searched wider (25 km) only when 10 km has none. */
    suspend fun nearest(start: Coordinate, targets: List<StopTarget>): List<NearestStop?> {
        require(targets.size in 1..3)
        val options = targets.map { target -> candidates(start, listOf(target)).single().ifEmpty { candidates(start, listOf(target), 25_000).single() } }
        val points = options.flatten()
        if (points.isEmpty()) return options.map { null }
        val legs = try { provider.matrix(listOf(start), points.map { it.location }, mode).single() }
            catch (_: com.toked.smartshopping.backend.catalog.ProviderFailure) { points.map { null } }
        return options.map { group ->
            group.mapNotNull { stop -> legs[points.indexOf(stop)]?.let { NearestStop(stop, it, it.distanceMeters) } }.minByOrNull { it.leg!!.durationSeconds }
                ?: group.map { NearestStop(it, null, start.metersTo(it.location)) }.minByOrNull { it.distanceMeters }
        }
    }

    suspend fun plan(start: Coordinate, targets: List<StopTarget>): PlannedRoute {
        require(targets.size in 1..3)
        val options = candidates(start, targets, perRetailer = candidatesPerRetailer)
        val missing = targets.zip(options).filter { it.second.isEmpty() }.map { it.first.retailerId }
        val groups = options.filter { it.isNotEmpty() }
        if (groups.isEmpty()) throw RouteUnavailable("NO_STORE_FOUND", missing)

        val points = groups.flatten()
        val order = best(groups, points, matrix(start, points))?.first ?: throw RouteUnavailable("ROUTE_UNAVAILABLE", missing)
        val line = provider.route(listOf(start) + order.map { it.location }, mode) ?: throw RouteUnavailable("ROUTE_UNAVAILABLE", missing)
        return PlannedRoute(order.zip(line.legs) { stop, leg -> PlannedStop(stop, leg) }, line, missing)
    }

    /** OPTIMIZE-02: road distance and time from the start through every set of places, from one matrix. A set that cannot be reached is left out. */
    suspend fun estimates(start: Coordinate, targets: List<StopTarget>): Map<Set<String>, Leg> {
        val groups = candidates(start, targets, perRetailer = candidatesPerRetailer).filter { it.isNotEmpty() }
        val points = groups.flatten()
        if (points.isEmpty()) return emptyMap()
        val matrix = matrix(start, points)
        return (1 until (1 shl groups.size)).map { mask -> groups.filterIndexed { i, _ -> mask shr i and 1 == 1 } }.mapNotNull { set ->
            best(set, points, matrix)?.let { (_, leg) -> set.map { it.first().retailerId }.toSet() to leg }
        }.toMap()
    }

    /** Row 0 is the start; row i+1 / column i is points[i]. */
    private suspend fun matrix(start: Coordinate, points: List<StopCandidate>) = points.map { it.location }.let { provider.matrix(listOf(start) + it, it, mode) }

    /** One branch per group and the order with the least time. */
    private fun best(groups: List<List<StopCandidate>>, points: List<StopCandidate>, matrix: List<List<Leg?>>): Pair<List<StopCandidate>, Leg>? {
        var best: Pair<List<StopCandidate>, Leg>? = null
        for (choice in choices(groups)) for (order in permutations(choice)) {
            var from = 0; var distance = 0.0; var duration = 0.0
            val feasible = order.all { stop ->
                val to = points.indexOf(stop)
                val leg = matrix[from][to] ?: return@all false
                distance += leg.distanceMeters; duration += leg.durationSeconds; from = to + 1; true
            }
            if (feasible && (best == null || duration < best.second.durationSeconds)) best = order to Leg(distance, duration)
        }
        return best
    }

    private fun choices(groups: List<List<StopCandidate>>): List<List<StopCandidate>> =
        groups.fold(listOf(emptyList())) { acc, group -> acc.flatMap { prefix -> group.map { prefix + it } } }

    private fun <T> permutations(values: List<T>): List<List<T>> =
        if (values.size <= 1) listOf(values) else values.flatMap { head -> permutations(values - head).map { listOf(head) + it } }
}
