package com.toked.smartshopping.backend.map

import com.toked.smartshopping.backend.catalog.ProviderFailure
import com.toked.smartshopping.backend.catalog.ProviderFailureCode
import com.toked.smartshopping.backend.catalog.ProviderHttp
import com.toked.smartshopping.backend.shopping.Coordinate
import kotlinx.serialization.json.*
import java.net.URI
import java.time.Clock
import java.time.Duration

/** Server-side Geoapify key (ADR-0004). Never logged or returned to clients. */
class GeoapifyConfig private constructor(val origin: URI, internal val apiKey: String) {
    override fun toString(): String = "GeoapifyConfig(credentials=redacted)"

    companion object {
        fun fromEnvironment(environment: Map<String, String> = System.getenv()): GeoapifyConfig? =
            environment["GEOAPIFY_API_KEY"]?.takeIf { it.isNotBlank() }?.let { validated("https://api.geoapify.com", it, false) }

        // HTTP is only for test fixtures on literal loopback.
        internal fun fixture(origin: String, apiKey: String = "fixturekey") = validated(origin, apiKey, true)

        private fun validated(origin: String, apiKey: String, fixture: Boolean): GeoapifyConfig {
            val uri = URI(origin)
            require(uri.scheme == "https" || (fixture && uri.scheme == "http" && uri.host == "127.0.0.1")) { "Geoapify requires HTTPS" }
            require(apiKey.length in 1..256 && apiKey.all { it.isLetterOrDigit() }) { "Invalid Geoapify API key format" }
            return GeoapifyConfig(uri, apiKey)
        }
    }
}

data class Place(val id: String, val name: String, val address: String?, val location: Coordinate, val distanceMeters: Double?)
/** `confidence` is the provider's 0..1 match score; null for a reverse lookup. */
data class Address(val formatted: String?, val location: Coordinate, val placeId: String?, val confidence: Double?)
data class Leg(val distanceMeters: Double, val durationSeconds: Double)
data class RouteLine(val legs: List<Leg>, val geometry: List<List<Double>>, val distanceMeters: Double, val durationSeconds: Double)

/** The map I/O a route needs. Implementations throw [ProviderFailure]; a missing matrix cell is null, never 0. */
interface MapProvider : AutoCloseable {
    suspend fun places(name: String, center: Coordinate, radiusMeters: Int, limit: Int): List<Place>
    suspend fun matrix(sources: List<Coordinate>, targets: List<Coordinate>, mode: String): List<List<Leg?>>
    /** null when the provider finds no path through the waypoints. */
    suspend fun route(waypoints: List<Coordinate>, mode: String): RouteLine?
    suspend fun geocode(query: String, bias: Coordinate?): List<Address>
    /** null when nothing is known at the point. */
    suspend fun reverseGeocode(point: Coordinate): Address?
    override fun close() = Unit
}

/**
 * Geoapify times a motorcycle on empty roads (8 min where Google Maps said 16) and its "approximated" traffic overshoots (25 min).
 * shortcut: 30 km/h average fits 4 Google Maps routes of 1.5-23 km (Thủ Đức, 23/12/2026, 14:30); recalibrate for rush hour or other cities.
 */
private const val MAX_AVERAGE_METERS_PER_SECOND = 30 / 3.6
private fun ridingLeg(meters: Double, freeFlowSeconds: Double) = Leg(meters, maxOf(freeFlowSeconds, meters / MAX_AVERAGE_METERS_PER_SECOND))

class GeoapifyClient(private val config: GeoapifyConfig, clock: Clock = Clock.systemUTC()) : MapProvider {
    private val http = ProviderHttp(Duration.ofSeconds(15), 8 * 1024 * 1024, clock)
    private val json = Json { ignoreUnknownKeys = true }

    override suspend fun places(name: String, center: Coordinate, radiusMeters: Int, limit: Int): List<Place> {
        // Verified 29/11/2026: Geoapify applies `limit` before the name filter (limit=5 found no Bách Hóa Xanh in District 1),
        // so ask for the maximum and trim here. Emart/Lotte Mart are tagged as malls/department stores in OSM.
        val body = http.get(config.origin, "/v2/places", mapOf(
            "categories" to "commercial.supermarket,commercial.convenience,commercial.shopping_mall,commercial.department_store", "name" to name,
            "filter" to "circle:${center.longitude},${center.latitude},$radiusMeters",
            "bias" to "proximity:${center.longitude},${center.latitude}", "limit" to "500", "apiKey" to config.apiKey))
        return parse(body) { root -> root.array("features").mapNotNull { feature ->
            val p = feature.jsonObject.obj("properties")
            val lat = p.double("lat") ?: return@mapNotNull null
            val lon = p.double("lon") ?: return@mapNotNull null
            Place(p.string("place_id") ?: return@mapNotNull null, p.string("name") ?: name, p.string("formatted"), Coordinate(lat, lon), p.double("distance"))
        }.sortedBy { it.distanceMeters ?: Double.MAX_VALUE }.take(limit) }
    }

    override suspend fun matrix(sources: List<Coordinate>, targets: List<Coordinate>, mode: String): List<List<Leg?>> {
        fun points(values: List<Coordinate>) = JsonArray(values.map { buildJsonObject { put("location", JsonArray(listOf(JsonPrimitive(it.longitude), JsonPrimitive(it.latitude)))) } })
        val request = buildJsonObject { put("mode", mode); put("sources", points(sources)); put("targets", points(targets)) }
        val body = http.post(config.origin, "/v1/routematrix", mapOf("apiKey" to config.apiKey), request.toString())
        return parse(body) { root ->
            val rows = root.array("sources_to_targets")
            if (rows.size != sources.size || rows.any { it.jsonArray.size != targets.size }) throw ProviderFailure(ProviderFailureCode.INVALID_RESPONSE)
            rows.map { row -> row.jsonArray.map { cell ->
                val o = cell.jsonObject
                val d = o.double("distance"); val t = o.double("time")
                if (d == null || t == null) null else ridingLeg(d, t)
            } }
        }
    }

    override suspend fun route(waypoints: List<Coordinate>, mode: String): RouteLine? {
        val body = http.get(config.origin, "/v1/routing", mapOf(
            "waypoints" to waypoints.joinToString("|") { "${it.latitude},${it.longitude}" }, "mode" to mode, "apiKey" to config.apiKey))
        return parse(body) { root ->
            val feature = root.array("features").firstOrNull()?.jsonObject ?: return@parse null
            val p = feature.obj("properties")
            val legs = p.array("legs").map { leg -> leg.jsonObject.let { ridingLeg(it.double("distance") ?: bad(), it.double("time") ?: bad()) } }
            val geometry = feature.obj("geometry")
            val lines = geometry.array("coordinates")
            // Geoapify documents both LineString and MultiLineString; flatten to one [lon, lat] path.
            val coordinates = if (geometry.string("type") == "LineString") lines else lines.flatMap { it.jsonArray }
            val path = coordinates.map { point -> point.jsonArray.let { listOf(it[0].jsonPrimitive.double, it[1].jsonPrimitive.double) } }
            if (legs.size != waypoints.size - 1 || path.size < 2) bad()
            RouteLine(legs, thin(path), p.double("distance") ?: bad(), legs.sumOf { it.durationSeconds })
        }
    }

    // MVP is Vietnam only, so other countries never crowd out a short address.
    override suspend fun geocode(query: String, bias: Coordinate?): List<Address> = addresses(http.get(config.origin, "/v1/geocode/search",
        listOfNotNull("text" to query, "filter" to "countrycode:vn", "lang" to "vi", "limit" to "5",
            bias?.let { "bias" to "proximity:${it.longitude},${it.latitude}" }, "apiKey" to config.apiKey).toMap()))
    override suspend fun reverseGeocode(point: Coordinate): Address? = addresses(http.get(config.origin, "/v1/geocode/reverse",
        mapOf("lat" to point.latitude.toString(), "lon" to point.longitude.toString(), "lang" to "vi", "apiKey" to config.apiKey))).firstOrNull()?.copy(confidence = null)
    private fun addresses(body: String): List<Address> = parse(body) { root -> root.array("features").mapNotNull { feature ->
        val p = feature.jsonObject.obj("properties")
        Address(p.string("formatted"), Coordinate(p.double("lat") ?: return@mapNotNull null, p.double("lon") ?: return@mapNotNull null),
            p.string("place_id"), (p["rank"] as? JsonObject)?.double("confidence")?.takeIf { it in 0.0..1.0 })
    } }

    override fun close() = http.close()

    private fun bad(): Nothing = throw ProviderFailure(ProviderFailureCode.INVALID_RESPONSE)
    private fun <T> parse(body: String, read: (JsonObject) -> T): T = try { read(json.parseToJsonElement(body).jsonObject) }
        catch (failure: ProviderFailure) { throw failure } catch (_: Exception) { bad() }
    private fun JsonObject.obj(name: String) = this[name]?.jsonObject ?: bad()
    private fun JsonObject.array(name: String) = this[name] as? JsonArray ?: bad()
    private fun JsonObject.string(name: String) = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.double(name: String) = (this[name] as? JsonPrimitive)?.doubleOrNull

    /** Keeps the response small for the phone; the line still passes through every original endpoint. */
    private fun thin(path: List<List<Double>>, max: Int = 2000): List<List<Double>> {
        if (path.size <= max) return path
        val step = (path.size + max - 1) / max
        return path.filterIndexed { index, _ -> index % step == 0 || index == path.lastIndex }
    }
}
