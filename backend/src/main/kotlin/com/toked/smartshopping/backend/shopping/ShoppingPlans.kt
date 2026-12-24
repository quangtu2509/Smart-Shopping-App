package com.toked.smartshopping.backend.shopping

import com.toked.smartshopping.backend.*
import com.toked.smartshopping.backend.catalog.ProviderFailure
import com.toked.smartshopping.backend.map.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.util.Base64
import java.util.UUID

@Serializable data class StoreAttribution(val text: String, val url: String)
@Serializable data class StoredMapResult(val stores: List<StoreSnapshot>, val status: String,
    val attribution: List<StoreAttribution>, val warnings: List<ShoppingWarning>)
@Serializable data class StoredMapPage(val map: StoredMapResult, val next_cursor: String?)

internal class ShoppingCursor(private val scope: List<String?>, cursor: String?) {
    val after: String? = cursor?.let {
        if (it.length > 4096) throw ApiFailure(400, "INVALID_CURSOR")
        val values = try { shoppingJson.decodeFromString<List<String?>>(String(Base64.getUrlDecoder().decode(it), Charsets.UTF_8)) }
        catch (_: IllegalArgumentException) { throw ApiFailure(400, "INVALID_CURSOR") }
        if (values.size != scope.size + 1 || values.dropLast(1) != scope || values.last().isNullOrBlank()) throw ApiFailure(400, "INVALID_CURSOR")
        values.last()
    }
    fun next(id: String): String = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(shoppingJson.encodeToString(scope + id).toByteArray(Charsets.UTF_8))
}

/** HTTP-facing orchestration; provider work is deliberately outside the Draft transaction. */
class ShoppingPlans(db: Database, auth: AuthService) {
    private val data = ShoppingData(db, auth)
    fun get(access: String, id: String): PlanView = data.read(access) { plan(parseId(id)) }
    fun list(access: String, status: String?, limit: Int, cursor: String?): Page<Plan> = data.read(access) {
        plans(status, limit, cursor)
    }
    /**
     * API-MAP-03. With a bbox and chosen chains the first page also looks for OSM branches in the area and keeps them as public Stores;
     * without a map provider, or when it fails, the stored ones are still returned.
     */
    suspend fun stores(access: String, bbox: String?, q: String?, retailers: String?, limit: Int, cursor: String?, map: MapProvider? = null): StoredMapPage {
        val chosen = retailers?.split(',').orEmpty()
        val search = map != null && bbox != null && chosen.isNotEmpty() && cursor == null
        val (stored, targets) = withContext(Dispatchers.IO) { data.read(access) { storedStores(bbox, q, retailers, limit, cursor) to if (search) mapTargets(chosen) else emptyList() } }
        if (!search) return stored
        fun warned(code: String, message: String) = stored.copy(map = stored.map.copy(status = if (stored.map.stores.isEmpty()) "EMPTY" else "PARTIAL", warnings = listOf(ShoppingWarning(code, message))))
        val (west, south, east, north) = bbox!!.split(',').map { it.toDouble() }
        val center = Coordinate((south + north) / 2, (west + east) / 2)
        val radius = center.metersTo(Coordinate(north, east))
        if (radius > 25_000) return warned("AREA_TOO_LARGE", "Khu vực quá rộng. Phóng to bản đồ rồi tìm lại để thấy đủ chi nhánh.")
        val found = try { targets.map { it.retailerId to map!!.places(it.name, center, radius.toInt().coerceAtLeast(500), 100).map(::branch) } }
            catch (_: ProviderFailure) { return warned("MAP_PROVIDER_UNAVAILABLE", "Chưa tìm được chi nhánh trên bản đồ. Đang hiện các cửa hàng đã lưu.") }
        return withContext(Dispatchers.IO) { data.read(access) {
            found.forEach { (retailer, places) -> branchStores(retailer, places) }
            storedStores(bbox, q, retailers, limit, cursor).let { it.copy(map = it.map.copy(status = if (it.map.stores.isEmpty()) "EMPTY" else "READY", warnings = emptyList())) }
        } }
    }
    /** API-MAP-04 (BR-69): one branch per chosen chain; a chain without one is still listed, with no store. */
    suspend fun nearestStores(access: String, body: JsonObject, planner: RoutePlanner?): NearestStoreResult {
        allowed(body, setOf("start_location", "retailer_ids"), setOf("travel_mode"))
        body["travel_mode"]?.takeUnless { it == JsonNull }?.let { if (string(it, "travel_mode") != "motorcycle") invalid("travel_mode", "INVALID_ENUM") }
        val start = coordinate(body["start_location"], "start_location")
        val ids = (body["retailer_ids"] as? JsonArray ?: invalid("retailer_ids", "INVALID_ARRAY")).map { string(it, "retailer_ids") }
        val targets = withContext(Dispatchers.IO) { data.read(access) { mapTargets(ids) } }
        planner ?: throw ApiFailure(503, "MAP_PROVIDER_UNCONFIGURED")
        val nearest = try { planner.nearest(start, targets) } catch (_: ProviderFailure) { throw ApiFailure(503, "MAP_PROVIDER_UNAVAILABLE") }
        val results = withContext(Dispatchers.IO) { data.read(access) { targets.zip(nearest) { target, stop ->
            if (stop == null) NearestRetailerStore(target.retailerId, null, null, null, "UNAVAILABLE")
            else NearestRetailerStore(target.retailerId, branchStores(target.retailerId, listOf(stop.candidate.source.removePrefix("GEOAPIFY:") to
                branch(Place("", stop.candidate.name, stop.candidate.address, stop.candidate.location, null)).second)).single(),
                stop.distanceMeters, stop.leg?.durationSeconds, if (stop.leg == null) "STRAIGHT_LINE" else "ROUTED")
        } } }
        fun kind(value: String) = results.filter { it.estimate_kind == value }.map { it.retailer_id }
        return NearestStoreResult(results, listOfNotNull(
            ShoppingWarning("NO_STORE_FOUND", "Không tìm thấy chi nhánh trong 25 km cho một số chuỗi.", kind("UNAVAILABLE")).takeIf { it.affected_ids.isNotEmpty() },
            ShoppingWarning("STRAIGHT_LINE_ONLY", "Chưa tính được đường đi; khoảng cách là đường thẳng.", kind("STRAIGHT_LINE")).takeIf { it.affected_ids.isNotEmpty() }), mapAttribution)
    }
    private fun branch(place: Place) = place.id to StoreSnapshot("", 1, null, place.name, place.address, place.location, "OSM", "PUBLIC")
    /** API-MAP-01. The query may be a home address: it is only passed to the provider, never stored or logged. */
    suspend fun geocode(access: String, body: JsonObject, map: MapProvider?): GeocodeResult {
        allowed(body, setOf("query"), setOf("bias"))
        val text = string(body["query"], "query").trim()
        if (text.isEmpty()) invalid("query", "REQUIRED")
        searchQuery(text)
        val bias = body["bias"]?.takeUnless { it == JsonNull }?.let { coordinate(it, "bias") }
        return GeocodeResult(lookup(access, map) { geocode(text, bias) }.map(::address), mapAttribution)
    }
    /** API-MAP-02. */
    suspend fun reverseGeocode(access: String, body: JsonObject, map: MapProvider?): ReverseGeocodeResult {
        allowed(body, setOf("location"))
        val point = coordinate(body["location"], "location")
        return ReverseGeocodeResult(lookup(access, map) { reverseGeocode(point) }?.let(::address), mapAttribution)
    }
    private suspend fun <T> lookup(access: String, map: MapProvider?, call: suspend MapProvider.() -> T): T {
        withContext(Dispatchers.IO) { data.read(access) { } }
        map ?: throw ApiFailure(503, "MAP_PROVIDER_UNCONFIGURED")
        return try { map.call() } catch (_: ProviderFailure) { throw ApiFailure(503, "MAP_PROVIDER_UNAVAILABLE") }
    }
    private fun address(found: Address) = AddressResult(found.formatted, found.location, found.placeId, found.confidence)
    fun store(access: String, id: String): StoreSnapshot = data.read(access) { store(id) }
    /** API-STORE-02. */
    fun createStore(access: String, key: String?, body: JsonObject): MutationResult = data.mutate(access, MutationRequest("POST", "/private-stores", key.orEmpty(), body)) {
        allowed(body, setOf("name", "location"), setOf("address", "confirm_duplicate"))
        val confirm = body["confirm_duplicate"]?.let { (it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.booleanOrNull ?: invalid("confirm_duplicate", "INVALID_BOOLEAN") } ?: false
        val store = createPrivateStore(string(body["name"], "name"), optional(body, "address"), coordinate(body["location"], "location"), confirm)
        MutationResult(201, shoppingJson.encodeToJsonElement(store), "/api/v1/stores/${store.id}")
    }
    /** API-STORE-03. */
    fun changeStore(access: String, id: String, key: String?, body: JsonObject): MutationResult = data.mutate(access, MutationRequest("PATCH", "/private-stores/$id", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version"), setOf("name", "location", "address"))
        MutationResult(200, shoppingJson.encodeToJsonElement(changePrivateStore(id, version(body), body["name"]?.let { string(it, "name") },
            body["location"]?.let { coordinate(it, "location") }, optional(body, "address"), "address" in body)))
    }
    /** API-STORE-10. */
    fun deleteStore(access: String, id: String, key: String?, expected: String?): MutationResult = data.mutate(access,
        MutationRequest("DELETE", "/private-stores/$id", key.orEmpty(), JsonNull, buildJsonObject { put("expected_version", expected) })) {
        deletePrivateStore(id, expected?.toIntOrNull()?.takeIf { it > 0 } ?: invalid("expected_version", "INVALID_INTEGER"))
        MutationResult(204)
    }
    /** API-STORE-05. */
    fun addStoreProduct(access: String, id: String, key: String?, body: JsonObject): MutationResult = data.mutate(access, MutationRequest("POST", "/private-stores/$id/products", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version", "category_id", "unit"), setOf("product_id", "custom_name", "package_size"))
        MutationResult(201, shoppingJson.encodeToJsonElement(addStoreProduct(id, version(body), optional(body, "product_id"), optional(body, "custom_name"),
            string(body["category_id"], "category_id"), optional(body, "package_size"), string(body["unit"], "unit"))))
    }
    /** API-STORE-06. */
    fun changeStoreProduct(access: String, id: String, productId: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("PATCH", "/private-stores/$id/products/$productId", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version"), setOf("custom_name", "category_id", "package_size", "unit", "status"))
        fun text(field: String) = body[field]?.let { string(it, field) }
        MutationResult(200, shoppingJson.encodeToJsonElement(changeStoreProduct(id, productId, version(body), text("custom_name"), text("category_id"),
            optional(body, "package_size"), "package_size" in body, text("unit"), text("status"))))
    }
    /** API-STORE-07. */
    fun setStoreOffer(access: String, id: String, productId: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("PUT", "/private-stores/$id/products/$productId/offer", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version", "price", "currency", "observed_at", "stock_status"))
        val stock = string(body["stock_status"], "stock_status").let { s -> StockStatus.entries.firstOrNull { it.name == s } ?: invalid("stock_status", "INVALID_ENUM") }
        MutationResult(200, shoppingJson.encodeToJsonElement(setStoreOffer(id, productId, version(body), string(body["price"], "price"), string(body["currency"], "currency"),
            string(body["observed_at"], "observed_at"), stock)))
    }
    /** API-STORE-08, or API-STORE-09 with `offerOnly`. */
    fun removeStoreProduct(access: String, id: String, productId: String, key: String?, expected: String?, offerOnly: Boolean): MutationResult = data.mutate(access,
        MutationRequest("DELETE", "/private-stores/$id/products/$productId" + if (offerOnly) "/offer" else "", key.orEmpty(), JsonNull, buildJsonObject { put("expected_version", expected) })) {
        val version = expected?.toIntOrNull()?.takeIf { it > 0 } ?: invalid("expected_version", "INVALID_INTEGER")
        MutationResult(200, if (offerOnly) shoppingJson.encodeToJsonElement(removeStoreOffer(id, productId, version)) else shoppingJson.encodeToJsonElement(removeStoreProduct(id, productId, version)))
    }

    fun create(access: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("POST", "/plans", key.orEmpty(), body)) {
        allowed(body, setOf("budget", "currency", "selections", "category_ids"))
        val result = createDraft(DraftInput(string(body["budget"], "budget"), string(body["currency"], "currency"),
            selections(body["selections"]), ids(body["category_ids"])))
        MutationResult(201, shoppingJson.encodeToJsonElement(result), "/api/v1/plans/${result.plan.id}")
    }
    fun patch(access: String, id: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("PATCH", "/plans/$id", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version"), setOf("budget", "selections", "category_ids"))
        val result = updatePlan(parseId(id), version(body), if ("budget" in body) string(body["budget"], "budget") else null,
            if ("selections" in body) selections(body["selections"]) else null,
            if ("category_ids" in body) ids(body["category_ids"]) else null)
        MutationResult(200, shoppingJson.encodeToJsonElement(result))
    }
    /** API-PLAN-05. A retry after success sees 404: the Plan no longer exists for its owner. */
    fun delete(access: String, id: String, key: String?, expected: String?): MutationResult = data.mutate(access,
        MutationRequest("DELETE", "/plans/$id", key.orEmpty(), JsonNull, buildJsonObject { put("expected_version", expected) })) {
        deletePlan(parseId(id), expected?.toIntOrNull()?.takeIf { it > 0 } ?: invalid("expected_version", "INVALID_INTEGER"))
        MutationResult(204)
    }
    /** API-LIST-02. */
    fun addItem(access: String, id: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("POST", "/plans/$id/items", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version", "quantity"), setOf("offer_ref", "expected_offer_version", "custom_name", "unit", "priority"))
        val input = try { shoppingJson.decodeFromJsonElement<ItemInput>(JsonObject(body - "expected_version")) }
            catch (_: IllegalArgumentException) { invalid("item", "INVALID_ITEM") }
        MutationResult(201, shoppingJson.encodeToJsonElement(addItem(parseId(id), version(body), input)))
    }
    /** API-LIST-03. */
    fun changeItem(access: String, id: String, itemId: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("PATCH", "/plans/$id/items/$itemId", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version"), setOf("quantity", "priority"))
        val priority = body["priority"]?.let { value -> string(value, "priority").let { p -> Priority.entries.firstOrNull { it.name == p } ?: invalid("priority", "INVALID_ENUM") } }
        MutationResult(200, shoppingJson.encodeToJsonElement(changeItem(parseId(id), parseId(itemId), version(body),
            body["quantity"]?.let { string(it, "quantity") }, priority)))
    }
    /** API-LIST-04. Essential items need confirm_essential=true. */
    fun removeItem(access: String, id: String, itemId: String, key: String?, expected: String?, confirmEssential: String?): MutationResult = data.mutate(access,
        MutationRequest("DELETE", "/plans/$id/items/$itemId", key.orEmpty(), JsonNull,
            buildJsonObject { put("expected_version", expected); put("confirm_essential", confirmEssential) })) {
        if (confirmEssential !in setOf(null, "true", "false")) invalid("confirm_essential", "INVALID_BOOLEAN")
        MutationResult(200, shoppingJson.encodeToJsonElement(removeItem(parseId(id), parseId(itemId),
            expected?.toIntOrNull()?.takeIf { it > 0 } ?: invalid("expected_version", "INVALID_INTEGER"), confirmEssential == "true")))
    }
    /** API-FINAL-01 for the current List; optimization options are not available yet. Reads only, so no idempotency record. */
    fun review(access: String, id: String, body: JsonObject): FinalizationReview = data.read(access) {
        allowed(body, setOf("expected_version"), setOf("optimization_option_id"))
        if (body["optimization_option_id"].let { it != null && it != JsonNull }) throw ApiFailure(422, "OPTIMIZATION_NOT_AVAILABLE")
        val current = row(parseId(id)).version
        if (current != version(body)) throw ApiFailure(409, "VERSION_CONFLICT", details = buildJsonObject { put("current_version", current) })
        reviewState(parseId(id), java.time.Instant.now()).review
    }
    /** API-FINAL-02. */
    fun finalize(access: String, id: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("POST", "/plans/$id/finalize", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version", "review_id", "confirm_price_changes"), setOf("confirmed_essential_action_ids"))
        val confirm = (body["confirm_price_changes"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: invalid("confirm_price_changes", "INVALID_BOOLEAN")
        MutationResult(200, shoppingJson.encodeToJsonElement(finalize(parseId(id), version(body), string(body["review_id"], "review_id"), confirm)))
    }
    /** API-FINAL-03. */
    fun reopen(access: String, id: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("POST", "/plans/$id/reopen", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version"))
        MutationResult(200, shoppingJson.encodeToJsonElement(reopen(parseId(id), version(body))))
    }
    /** API-SESSION-01. */
    fun startSession(access: String, id: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("POST", "/plans/$id/shopping-sessions", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version", "plan_revision"), setOf("route_id"))
        val revision = (body["plan_revision"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalid("plan_revision", "INVALID_INTEGER")
        val result = startSession(parseId(id), version(body), revision, body["route_id"]?.takeUnless { it == JsonNull }?.let { string(it, "route_id") })
        MutationResult(201, shoppingJson.encodeToJsonElement(result), "/api/v1/shopping-sessions/${result.id}")
    }
    /** API-SESSION-02. */
    fun session(access: String, id: String): SessionView = data.read(access) { session(parseId(id)) }
    /** API-SESSION-03. Only the three User outcomes are accepted; REPLACED/SKIPPED belong to other flows. */
    fun itemOutcome(access: String, id: String, itemId: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("PATCH", "/shopping-sessions/$id/items/$itemId/outcome", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version", "status"))
        val status = string(body["status"], "status").let { value ->
            listOf(ItemOutcome.PENDING, ItemOutcome.PURCHASED, ItemOutcome.REMOVED_BY_USER).firstOrNull { it.name == value } ?: invalid("status", "INVALID_ENUM") }
        MutationResult(200, shoppingJson.encodeToJsonElement(itemOutcome(parseId(id), parseId(itemId), version(body), status)))
    }
    /** API-SESSION-04. */
    fun createItemProposal(access: String, id: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("POST", "/shopping-sessions/$id/item-change-proposals", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version", "kind", "offer_ref", "expected_offer_version", "quantity"), setOf("item_id", "priority"))
        val kind = string(body["kind"], "kind").let { k -> ChangeKind.entries.firstOrNull { it.name == k } ?: invalid("kind", "INVALID_ENUM") }
        val ref = try { shoppingJson.decodeFromJsonElement<OfferRef>(body.getValue("offer_ref")) } catch (_: IllegalArgumentException) { invalid("offer_ref", "INVALID_OFFER_REF") }
        val priority = body["priority"]?.takeUnless { it == JsonNull }?.let { string(it, "priority") }?.let { p -> Priority.entries.firstOrNull { it.name == p } ?: invalid("priority", "INVALID_ENUM") }
        val result = createItemProposal(parseId(id), version(body), kind, body["item_id"]?.takeUnless { it == JsonNull }?.let { parseId(string(it, "item_id")) },
            ItemInput(string(body["quantity"], "quantity"), ref, string(body["expected_offer_version"], "expected_offer_version")), priority)
        MutationResult(201, shoppingJson.encodeToJsonElement(result), "/api/v1/shopping-sessions/$id/item-change-proposals/${result.id}")
    }
    /** API-SESSION-05. */
    fun itemProposal(access: String, id: String, proposalId: String): ItemChangeProposal = data.read(access) { itemProposal(parseId(id), parseId(proposalId)) }
    /** API-SESSION-06. */
    fun confirmItemProposal(access: String, id: String, proposalId: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("POST", "/shopping-sessions/$id/item-change-proposals/$proposalId/confirm", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version", "accept_route_change"), setOf("route_proposal_id"))
        val accept = (body["accept_route_change"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: invalid("accept_route_change", "INVALID_BOOLEAN")
        MutationResult(200, shoppingJson.encodeToJsonElement(confirmItemProposal(parseId(id), parseId(proposalId), version(body),
            body["route_proposal_id"]?.takeUnless { it == JsonNull }?.let { parseId(string(it, "route_proposal_id")) }, accept)))
    }
    /** API-SESSION-07. */
    fun rejectItemProposal(access: String, id: String, proposalId: String, key: String?, expected: String?): MutationResult = data.mutate(access,
        MutationRequest("DELETE", "/shopping-sessions/$id/item-change-proposals/$proposalId", key.orEmpty(), JsonNull, buildJsonObject { put("expected_version", expected) })) {
        rejectItemProposal(parseId(id), parseId(proposalId), expected?.toIntOrNull()?.takeIf { it > 0 } ?: invalid("expected_version", "INVALID_INTEGER"))
        MutationResult(204)
    }
    /** API-ROUTE-04, same shape as createRoute: read, map I/O outside any transaction, commit with the version re-checked. */
    suspend fun createRouteProposal(access: String, id: String, key: String?, body: JsonObject, planner: com.toked.smartshopping.backend.map.RoutePlanner?): MutationResult {
        allowed(body, setOf("expected_version", "item_change_proposal_id", "start_location"))
        if (key.isNullOrBlank()) throw ApiFailure(400, "IDEMPOTENCY_KEY_REQUIRED")
        val start = coordinate(body["start_location"], "start_location")
        val sessionId = parseId(id); val expected = version(body)
        val proposalId = parseId(string(body["item_change_proposal_id"], "item_change_proposal_id"))
        val targets = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { data.read(access) { changeTargets(sessionId, expected, proposalId) } }
        planner ?: throw ApiFailure(503, "MAP_PROVIDER_UNCONFIGURED")
        var planned: com.toked.smartshopping.backend.map.PlannedRoute? = null
        var before: com.toked.smartshopping.backend.map.PlannedRoute? = null
        var failure: String? = null
        try {
            val route = planner.plan(start, targets.after)
            // The other stops alone are not an answer: the new item's place has to be on the route.
            if (targets.added in route.missingRetailerIds) failure = "NO_STORE_FOUND"
            else { before = targets.before.takeIf { it.isNotEmpty() }?.let { planner.plan(start, it) }; planned = route }
        } catch (unavailable: com.toked.smartshopping.backend.map.RouteUnavailable) { failure = unavailable.code }
        catch (_: com.toked.smartshopping.backend.catalog.ProviderFailure) { failure = "MAP_PROVIDER_UNAVAILABLE" }
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            data.mutate(access, MutationRequest("POST", "/shopping-sessions/$id/route-update-proposals", key, body)) {
                val result = saveRouteProposal(sessionId, expected, proposalId, start, targets.added, planned, before?.line, failure)
                MutationResult(202, shoppingJson.encodeToJsonElement(result), "/api/v1/shopping-sessions/$id/route-update-proposals/${result.id}")
            }
        }
    }
    /** API-ROUTE-05. */
    fun routeProposal(access: String, id: String, proposalId: String): RouteUpdateProposal = data.read(access) { routeProposal(parseId(id), parseId(proposalId)) }
    /** API-SESSION-09. */
    fun completeSession(access: String, id: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("POST", "/shopping-sessions/$id/complete", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version", "confirmed_skip_pending_ids"))
        val confirmed = (body["confirmed_skip_pending_ids"] as? JsonArray ?: invalid("confirmed_skip_pending_ids", "INVALID_ARRAY"))
            .map { string(it, "confirmed_skip_pending_ids") }
        MutationResult(200, shoppingJson.encodeToJsonElement(completeSession(parseId(id), version(body), confirmed)))
    }
    /** API-HISTORY-01/02. */
    fun histories(access: String, from: String?, to: String?, limit: Int, cursor: String?): Page<HistorySnapshot> = data.read(access) { histories(from, to, limit, cursor) }
    fun history(access: String, id: String): HistorySnapshot = data.read(access) { history(parseId(id)) }
    /** API-TEMPLATE-01. */
    fun createTemplate(access: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("POST", "/templates", key.orEmpty(), body)) {
        allowed(body, setOf("name"), setOf("source_plan_id", "source_history_id"))
        fun source(field: String) = body[field]?.takeUnless { it == JsonNull }?.let { parseId(string(it, field)) }
        val result = createTemplate(string(body["name"], "name"), source("source_plan_id"), source("source_history_id"))
        MutationResult(201, shoppingJson.encodeToJsonElement(result), "/api/v1/templates/${result.id}")
    }
    /** API-TEMPLATE-02/03. */
    fun templates(access: String, q: String?, limit: Int, cursor: String?): Page<Template> = data.read(access) { templates(q, limit, cursor) }
    fun template(access: String, id: String): Template = data.read(access) { template(parseId(id)) }
    /** API-TEMPLATE-04. Like API-PLAN-05, a retry after success sees 404. */
    fun deleteTemplate(access: String, id: String, key: String?, expected: String?): MutationResult = data.mutate(access,
        MutationRequest("DELETE", "/templates/$id", key.orEmpty(), JsonNull, buildJsonObject { put("expected_version", expected) })) {
        deleteTemplate(parseId(id), expected?.toIntOrNull()?.takeIf { it > 0 } ?: invalid("expected_version", "INVALID_INTEGER"))
        MutationResult(204)
    }
    /** API-TEMPLATE-05. The caller starts the catalog job for (resource_id, input_version) after commit. */
    fun reuseTemplate(access: String, id: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("POST", "/templates/$id/reuse", key.orEmpty(), body)) {
        allowed(body, setOf("expected_template_version", "budget", "currency", "selections", "category_ids"))
        val expected = (body["expected_template_version"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 }
            ?: invalid("expected_template_version", "INVALID_INTEGER")
        val run = reuseTemplate(parseId(id), expected, DraftInput(string(body["budget"], "budget"), string(body["currency"], "currency"),
            selections(body["selections"]), ids(body["category_ids"])))
        MutationResult(202, shoppingJson.encodeToJsonElement(run), "/api/v1/plans/${run.resource_id}/template-reuse-runs/${run.id}")
    }
    /** API-TEMPLATE-06. */
    fun templateRun(access: String, planId: String, runId: String): TemplateReuseRun = data.read(access) { templateRun(parseId(planId), parseId(runId)) }
    /** API-TEMPLATE-07. */
    fun acceptTemplateMatches(access: String, id: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("POST", "/plans/$id/template-matches/accept", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version", "run_id", "matches"))
        val matches = (body["matches"] as? JsonArray ?: invalid("matches", "INVALID_ARRAY")).also { if (it.size > 200) invalid("matches", "TOO_MANY") }.map { element ->
            val match = element as? JsonObject ?: invalid("matches", "INVALID_MATCH")
            allowed(match, setOf("template_item_id", "offer_ref", "expected_offer_version", "quantity"))
            val ref = try { shoppingJson.decodeFromJsonElement<OfferRef>(match.getValue("offer_ref")) } catch (_: IllegalArgumentException) { invalid("matches", "INVALID_OFFER_REF") }
            string(match["template_item_id"], "template_item_id") to ItemInput(string(match["quantity"], "quantity"), ref, string(match["expected_offer_version"], "expected_offer_version"))
        }
        MutationResult(200, shoppingJson.encodeToJsonElement(acceptTemplateMatches(parseId(id), version(body), parseId(string(body["run_id"], "run_id")), matches)))
    }
    /**
     * API-ROUTE-01: read the targets, run the map I/O with no transaction open, then commit with the Plan version re-checked.
     * The run is computed before it returns, so the 202 Run is already SUCCEEDED or FAILED.
     * shortcut: a replay with the same key repeats the map calls before getting the cached Run; add a pre-check if quota matters.
     */
    suspend fun createRoute(access: String, id: String, key: String?, body: JsonObject, planner: com.toked.smartshopping.backend.map.RoutePlanner?): MutationResult {
        allowed(body, setOf("expected_version", "plan_revision", "start_location"), setOf("travel_mode", "manual_stops", "skipped_retailer_ids"))
        if (key.isNullOrBlank()) throw ApiFailure(400, "IDEMPOTENCY_KEY_REQUIRED")
        val mode = body["travel_mode"]?.takeUnless { it == JsonNull }?.let { string(it, "travel_mode") } ?: "motorcycle"
        if (mode != "motorcycle") invalid("travel_mode", "INVALID_ENUM")
        val revision = (body["plan_revision"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalid("plan_revision", "INVALID_INTEGER")
        val start = coordinate(body["start_location"], "start_location")
        val manualArray = body["manual_stops"]?.takeUnless { it == JsonNull }?.let { it as? JsonArray ?: invalid("manual_stops", "INVALID_ARRAY") } ?: JsonArray(emptyList())
        if (manualArray.size > 3) invalid("manual_stops", "STORE_LIMIT_EXCEEDED")
        val manual = manualArray.associate { element ->
            val stop = element as? JsonObject ?: invalid("manual_stops", "INVALID_STOP")
            allowed(stop, setOf("retailer_id", "location"), setOf("place_id", "name", "address"))
            fun label(field: String) = stop[field]?.takeUnless { it == JsonNull }?.let { string(it, "manual_stops").trim() }
                ?.also { if (it.isEmpty() || it.length > 200) invalid("manual_stops", "INVALID_STOP") }
            string(stop["retailer_id"], "manual_stops") to ChosenStop(coordinate(stop["location"], "manual_stops"), label("place_id"), label("name"), label("address"))
        }
        if (manual.size != manualArray.size) invalid("manual_stops", "DUPLICATE_STORE")
        val skippedArray = body["skipped_retailer_ids"]?.takeUnless { it == JsonNull }?.let { it as? JsonArray ?: invalid("skipped_retailer_ids", "INVALID_ARRAY") } ?: JsonArray(emptyList())
        if (skippedArray.size > 3) invalid("skipped_retailer_ids", "STORE_LIMIT_EXCEEDED")
        val skipped = skippedArray.map { string(it, "skipped_retailer_ids") }.toSet()
        val planId = parseId(id)
        val expected = version(body)
        val targets = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { data.read(access) { routeTargets(planId, expected, revision, manual, skipped) } }
        planner ?: throw ApiFailure(503, "MAP_PROVIDER_UNCONFIGURED")
        var planned: com.toked.smartshopping.backend.map.PlannedRoute? = null
        var failure: Pair<String, List<String>>? = null
        try { planned = planner.plan(start, targets) }
        catch (unavailable: com.toked.smartshopping.backend.map.RouteUnavailable) { failure = unavailable.code to unavailable.missingRetailerIds }
        catch (_: com.toked.smartshopping.backend.catalog.ProviderFailure) { failure = "MAP_PROVIDER_UNAVAILABLE" to emptyList() }
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            data.mutate(access, MutationRequest("POST", "/plans/$id/route-runs", key, body)) {
                val run = saveRoute(planId, expected, revision, start, mode, planned, failure, skipped.sorted())
                MutationResult(202, shoppingJson.encodeToJsonElement(run), "/api/v1/plans/$id/route-runs/${run.id}")
            }
        }
    }
    /** Branch candidates for the route screen (read-only, one Places call per retailer). Only 10 km or the wider 25 km search. */
    suspend fun routeCandidates(access: String, id: String, latitude: String?, longitude: String?, radius: String?,
        planner: com.toked.smartshopping.backend.map.RoutePlanner?): RouteCandidates {
        val start = coordinate(buildJsonObject { put("latitude", latitude?.toDoubleOrNull()); put("longitude", longitude?.toDoubleOrNull()) }, "location")
        val meters = radius?.toIntOrNull() ?: if (radius == null) 10_000 else invalid("radius_m", "INVALID_INTEGER")
        if (meters !in setOf(10_000, 25_000)) invalid("radius_m", "OUT_OF_RANGE")
        val planId = parseId(id)
        val targets = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { data.read(access) { routeTargets(planId, null, null, emptyMap()) } }
        planner ?: throw ApiFailure(503, "MAP_PROVIDER_UNCONFIGURED")
        val found = try { planner.candidates(start, targets, meters) }
            catch (_: com.toked.smartshopping.backend.catalog.ProviderFailure) { throw ApiFailure(503, "MAP_PROVIDER_UNAVAILABLE") }
        return RouteCandidates(targets.zip(found) { target, list -> RetailerCandidates(target.retailerId, target.name, list.map {
            val placeId = it.source.substringAfter("GEOAPIFY:", "").ifEmpty { null }
            RouteCandidate(placeId, it.storeId, it.name, it.address, it.location, it.distanceMeters, if (placeId != null) "GEOAPIFY" else it.source)
        }) }, meters, mapAttribution)
    }
    /** API-COMPARE-02. */
    fun baskets(access: String, id: String): BasketComparison = data.read(access) { basketComparison(parseId(id)) }
    /** API-OPT-01, same shape as createRoute. Without a start point or map data the options simply have no travel time. */
    suspend fun createOptimization(access: String, id: String, key: String?, body: JsonObject, planner: com.toked.smartshopping.backend.map.RoutePlanner?): MutationResult {
        allowed(body, setOf("expected_version", "mode"), setOf("start_location"))
        if (key.isNullOrBlank()) throw ApiFailure(400, "IDEMPOTENCY_KEY_REQUIRED")
        val mode = string(body["mode"], "mode")
        if (mode !in setOf("CHEAPEST", "CONVENIENT", "BALANCED")) invalid("mode", "INVALID_ENUM")
        val start = body["start_location"]?.takeUnless { it == JsonNull }?.let { coordinate(it, "start_location") }
        val planId = parseId(id); val expected = version(body)
        val targets = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { data.read(access) { selectionTargets(planId, expected) } }
        val travel = if (start == null || planner == null) emptyMap() else
            try { planner.estimates(start, targets) } catch (_: com.toked.smartshopping.backend.catalog.ProviderFailure) { emptyMap() }
        return kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            data.mutate(access, MutationRequest("POST", "/plans/$id/optimization-runs", key, body)) {
                val run = createOptimization(planId, expected, mode, travel)
                MutationResult(202, shoppingJson.encodeToJsonElement(run), "/api/v1/plans/$id/optimization-runs/${run.id}")
            }
        }
    }
    /** API-OPT-02. */
    fun optimizationRun(access: String, planId: String, runId: String): PlanRun = data.read(access) { planRun(parseId(planId), parseId(runId), "OPTIMIZATION") }
    /** API-OPT-03. */
    fun acceptOptimization(access: String, id: String, runId: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("POST", "/plans/$id/optimization-runs/$runId/accept", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version", "option_id", "action_ids", "confirmed_essential_action_ids"))
        MutationResult(200, shoppingJson.encodeToJsonElement(acceptOptimization(parseId(id), parseId(runId), version(body), string(body["option_id"], "option_id"),
            ids(body["action_ids"], "action_ids"), ids(body["confirmed_essential_action_ids"], "confirmed_essential_action_ids"))))
    }
    /** API-SUGGEST-01..03. */
    fun createSuggestions(access: String, id: String, key: String?, body: JsonObject): MutationResult = data.mutate(access, MutationRequest("POST", "/plans/$id/suggestion-runs", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version"))
        val run = createSuggestions(parseId(id), version(body))
        MutationResult(202, shoppingJson.encodeToJsonElement(run), "/api/v1/plans/$id/suggestion-runs/${run.id}")
    }
    fun suggestionRun(access: String, planId: String, runId: String): PlanRun = data.read(access) { planRun(parseId(planId), parseId(runId), "SUGGESTION") }
    fun acceptSuggestions(access: String, id: String, runId: String, key: String?, body: JsonObject): MutationResult = data.mutate(access,
        MutationRequest("POST", "/plans/$id/suggestion-runs/$runId/accept", key.orEmpty(), body)) {
        allowed(body, setOf("expected_version", "suggestion_ids"))
        MutationResult(200, shoppingJson.encodeToJsonElement(acceptSuggestions(parseId(id), parseId(runId), version(body), ids(body["suggestion_ids"], "suggestion_ids"))))
    }
    /** API-ROUTE-02. */
    fun routeRun(access: String, planId: String, runId: String): RouteRun = data.read(access) { routeRun(parseId(planId), parseId(runId)) }
    private fun coordinate(value: JsonElement?, field: String): Coordinate {
        val o = value as? JsonObject ?: invalid(field, "INVALID_COORDINATE")
        if (o.keys != setOf("latitude", "longitude")) invalid(field, "INVALID_COORDINATE")
        fun number(name: String) = (o[name] as? JsonPrimitive)?.takeUnless { it.isString }?.doubleOrNull?.takeIf { it.isFinite() } ?: invalid(field, "INVALID_COORDINATE")
        val point = Coordinate(number("latitude"), number("longitude"))
        if (point.latitude !in -90.0..90.0 || point.longitude !in -180.0..180.0) invalid(field, "INVALID_COORDINATE")
        return point
    }
    private fun version(body: JsonObject): Int {
        val expected = body["expected_version"] as? JsonPrimitive ?: invalid("expected_version", "INVALID_INTEGER")
        val version = if (!expected.isString) expected.intOrNull else null
        if (version == null || version <= 0) invalid("expected_version", "INVALID_INTEGER")
        return version
    }
    private fun allowed(body: JsonObject, required: Set<String>, optional: Set<String> = emptySet()) {
        if ((body.keys - required - optional).isNotEmpty()) throw ApiFailure(400, "UNKNOWN_FIELD")
        if (!body.keys.containsAll(required)) throw ApiFailure(400, "MALFORMED_REQUEST")
    }
    private fun string(value: JsonElement?, field: String): String =
        (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid(field, "INVALID_STRING")
    private fun optional(body: JsonObject, field: String): String? = body[field]?.takeUnless { it == JsonNull }?.let { string(it, field) }
    private fun selections(value: JsonElement?): List<Selection> {
        val array = value as? JsonArray ?: invalid("selections", "INVALID_ARRAY")
        if (array.size > 3) invalid("selections", "STORE_LIMIT_EXCEEDED")
        return array.map { element ->
            val obj = element as? JsonObject ?: invalid("selections", "INVALID_SELECTION")
            if ((obj.keys - setOf("retailer_id", "store_id")).isNotEmpty()) throw ApiFailure(400, "UNKNOWN_FIELD")
            Selection(obj["retailer_id"]?.takeUnless { it == JsonNull }?.let { string(it, "selections") },
                obj["store_id"]?.takeUnless { it == JsonNull }?.let { string(it, "selections") })
        }
    }
    private fun ids(value: JsonElement?, field: String = "category_ids"): List<String> {
        val array = value as? JsonArray ?: invalid(field, "INVALID_ARRAY")
        if (array.size > 1000) invalid(field, "TOO_MANY")
        return array.map { string(it, field) }
    }
}

internal val mapAttribution = listOf(StoreAttribution("© OpenStreetMap contributors", "https://www.openstreetmap.org/copyright"),
    StoreAttribution("Powered by Geoapify", "https://www.geoapify.com/"))
internal fun pageLimit(value: Int) { if (value !in 1..100) invalid("limit", "OUT_OF_RANGE") }
internal fun searchQuery(value: String?) { if ((value?.length ?: 0) > 200) invalid("q", "TOO_LONG") }
