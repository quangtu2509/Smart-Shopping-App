package com.toked.smartshopping.shopping

import com.toked.smartshopping.auth.AuthFailure
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class PlanReference(val id: String, val name: String, val status: String, val retailerIds:List<String> = emptyList())
data class PlanReferencePage(val items: List<PlanReference>, val nextCursor: String?)
data class PlanPage(val items: List<ShoppingPlan>, val nextCursor: String?)
data class PlanStore(val id: String, val retailerId: String?, val name: String, val address: String?, val private: Boolean,
    /** null for a chain branch whose source publishes no coordinates. */
    val location: GeoPoint? = null, val version: Int = 1)
/** API-MAP-04: `kind` ROUTED has road distance and time, STRAIGHT_LINE only a straight distance, UNAVAILABLE has no store. */
data class NearestStore(val retailerId: String, val store: PlanStore?, val meters: Double?, val seconds: Double?, val kind: String)
data class AddressOption(val label: String, val location: GeoPoint)
data class PlanStorePage(val items: List<PlanStore>, val nextCursor: String?, val warnings: List<String>, val attribution: List<String>)
/** STORE-02: `custom` is false when the name comes from the shared catalog; `offer` null means no price yet, never 0 ₫. */
data class StoreProduct(val id: String, val name: String, val custom: Boolean, val categoryId: String, val packageSize: String?, val unit: String,
    val active: Boolean, val offer: Offer?) {
    /** What one price buys. The backend names the unit of a chosen item the same way. */
    val saleUnit get() = if (packageSize == null || packageSize == "1") unit else "gói $packageSize $unit"
}
data class StoreCatalogPage(val store: PlanStore, val items: List<StoreProduct>, val nextCursor: String?, val warnings: List<String>)
data class StoreProductChange(val storeVersion: Int, val item: StoreProduct)
data class PlanMutation(val key: String, val body: String, val planId: String? = null)

private val MARKS = Regex("\\p{Mn}+")
private fun plain(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFKD).replace(MARKS, "").lowercase().replace('đ', 'd')
/** Search boxes accept typing without accents: "sua" finds "Sữa". */
internal fun String.matchesSearch(query: String) = query.isBlank() || plain(this).contains(plain(query.trim()))

interface PlanGateway : CatalogGateway {
    suspend fun planMaxStores(): Int
    suspend fun planReferences(kind: String, cursor: String?): PlanReferencePage
    suspend fun planStores(retailerId: String?, query: String, cursor: String?): PlanStorePage
    suspend fun planStore(id: String): PlanStore
    suspend fun plans(cursor: String?): PlanPage
    suspend fun plan(id: String): ShoppingPlanView
    suspend fun savePlan(mutation: PlanMutation): ShoppingPlanView
    suspend fun deletePlan(id: String, version: Int): Unit = throw AuthFailure.Unconfigured()
    suspend fun removeItem(planId: String, itemId: String, version: Int, confirmEssential: Boolean): ShoppingPlanView = throw AuthFailure.Unconfigured()
    suspend fun reviewPlan(planId: String, version: Int): FinalizationReview = throw AuthFailure.Unconfigured()
    suspend fun finalizePlan(planId: String, mutation: PlanMutation): Unit = throw AuthFailure.Unconfigured()
    suspend fun reopenPlan(planId: String, mutation: PlanMutation): ShoppingPlanView = throw AuthFailure.Unconfigured()
    /** API-SESSION-01; resumes the Plan's active Session when one already exists. */
    suspend fun startSession(planId: String, mutation: PlanMutation): ShoppingSession = throw AuthFailure.Unconfigured()
    suspend fun session(id: String): ShoppingSession = throw AuthFailure.Unconfigured()
    suspend fun sessionOutcome(sessionId: String, itemId: String, mutation: PlanMutation): ShoppingSession = throw AuthFailure.Unconfigured()
    suspend fun completeSession(sessionId: String, mutation: PlanMutation): ShoppingHistory = throw AuthFailure.Unconfigured()
    /** SESSION-03 / ROUTE-02: propose, review the new route when the place is not on it, then confirm both together. */
    suspend fun proposeItem(sessionId: String, mutation: PlanMutation): ItemProposal = throw AuthFailure.Unconfigured()
    suspend fun proposeRoute(sessionId: String, mutation: PlanMutation): RouteProposal = throw AuthFailure.Unconfigured()
    suspend fun confirmItem(sessionId: String, proposalId: String, mutation: PlanMutation): ShoppingSession = throw AuthFailure.Unconfigured()
    suspend fun histories(cursor: String?): HistoryPage = throw AuthFailure.Unconfigured()
    suspend fun saveTemplate(mutation: PlanMutation): ShoppingTemplate = throw AuthFailure.Unconfigured()
    suspend fun templates(cursor: String?): TemplatePage = throw AuthFailure.Unconfigured()
    suspend fun deleteTemplate(id: String, version: Int): Unit = throw AuthFailure.Unconfigured()
    /** API-TEMPLATE-05..07. */
    suspend fun reuseTemplate(templateId: String, mutation: PlanMutation): ReuseRun = throw AuthFailure.Unconfigured()
    suspend fun reuseRun(planId: String, runId: String): ReuseRun = throw AuthFailure.Unconfigured()
    suspend fun acceptMatches(planId: String, mutation: PlanMutation): ShoppingPlanView = throw AuthFailure.Unconfigured()
    /** API-ROUTE-01; the backend computes before answering, so the 202 Run is already SUCCEEDED or FAILED. */
    suspend fun createRoute(planId: String, mutation: PlanMutation): RouteRun = throw AuthFailure.Unconfigured()
    /** Branches of each retailer near `start` (read-only); `radius` is 10000 or the wider 25000. */
    suspend fun routeCandidates(planId: String, start: GeoPoint, radius: Int): RouteCandidates = throw AuthFailure.Unconfigured()
    /** API-COMPARE-02 and API-OPT-01/03; the run is computed before the answer. */
    suspend fun baskets(planId: String): BasketComparison = throw AuthFailure.Unconfigured()
    suspend fun optimize(planId: String, mutation: PlanMutation): OptimizationRun = throw AuthFailure.Unconfigured()
    suspend fun acceptOptimization(planId: String, runId: String, mutation: PlanMutation): ShoppingPlanView = throw AuthFailure.Unconfigured()
    suspend fun suggest(planId: String, mutation: PlanMutation): SuggestionRun = throw AuthFailure.Unconfigured()
    suspend fun acceptSuggestions(planId: String, runId: String, mutation: PlanMutation): ShoppingPlanView = throw AuthFailure.Unconfigured()
    /** API-MAP-01/03/04: exploring without a Plan. */
    suspend fun geocode(query: String, bias: GeoPoint?): List<AddressOption> = throw AuthFailure.Unconfigured()
    suspend fun mapStores(area: MapArea, retailerIds: List<String>): PlanStorePage = throw AuthFailure.Unconfigured()
    suspend fun nearestStores(start: GeoPoint, retailerIds: List<String>): List<NearestStore> = throw AuthFailure.Unconfigured()
    /** API-MAP-02; null when nothing is known about the point. */
    suspend fun addressAt(point: GeoPoint): AddressOption? = throw AuthFailure.Unconfigured()
    /** API-STORE-02..09. A null id creates; removals answer the Store's new version. */
    suspend fun storeCatalog(storeId: String, query: String, cursor: String?): StoreCatalogPage = throw AuthFailure.Unconfigured()
    suspend fun saveStore(storeId: String?, mutation: PlanMutation): PlanStore = throw AuthFailure.Unconfigured()
    suspend fun saveStoreProduct(storeId: String, productId: String?, mutation: PlanMutation): StoreProductChange = throw AuthFailure.Unconfigured()
    suspend fun setStoreOffer(storeId: String, productId: String, mutation: PlanMutation): StoreProductChange = throw AuthFailure.Unconfigured()
    suspend fun removeStoreProduct(storeId: String, productId: String, version: Int, offerOnly: Boolean): Int = throw AuthFailure.Unconfigured()
    /** API-STORE-10. */
    suspend fun deleteStore(storeId: String, version: Int): Unit = throw AuthFailure.Unconfigured()
}

/** The per-minute limit of map, search, optimize and suggestion requests; null for any other failure. */
internal fun tooFast(failure: Exception): String? = (failure as? AuthFailure.Http)?.takeIf { it.status == 429 }?.let { "Bạn thao tác quá nhanh. Chờ ${it.retryAfter ?: 60} giây rồi thử lại." }

internal suspend fun PlanGateway.allReferences(kind: String): List<PlanReference> {
    val result = mutableListOf<PlanReference>(); val seen = mutableSetOf<String>()
    var cursor: String? = null
    do {
        val page = planReferences(kind, cursor)
        result += page.items
        cursor = page.nextCursor
        if (cursor != null && !seen.add(cursor)) throw AuthFailure.InvalidResponse()
    } while (cursor != null)
    return result.distinctBy { it.id }
}

/** API-FINAL-01: `view` holds the items and server totals with current catalog prices applied. */
data class FinalizationReview(val id: String, val planVersion: Int, val view: ShoppingPlanView, val priceChangedItemIds: List<String>,
    val storeCount: Int, val canFinalize: Boolean)

data class PlanDraft(val budget: String = "", val currency: String = "VND", val selections: List<Selection> = emptyList(),
    val categoryIds: List<String> = emptyList()) {
    fun budgetError(): String? {
        val value = budget.trim()
        if (value.length !in 1..128 || !value.matches(Regex("[0-9]+"))) return "Nhập số tiền, ví dụ 500000; không dùng dấu phân cách hàng nghìn."
        val amount = value.toBigDecimal()
        if (amount.signum() <= 0) return "Ngân sách phải lớn hơn 0."
        if (currency != "VND" || amount.stripTrailingZeros().scale() > 0) return "Ngân sách VND phải là số tiền nguyên."
        return null
    }
    fun errors(maxStores: Int?): Map<String, String> = buildMap {
        budgetError()?.let { put("budget", it) }
        if (maxStores == null) put("selections", "Chưa tải được giới hạn cửa hàng. Hãy thử lại.")
        else if (selections.isEmpty()) put("selections", "Chọn ít nhất một chuỗi hoặc cửa hàng.")
        else if (selections.size > maxStores) put("selections", "Chỉ chọn tối đa $maxStores nơi mua.")
        if (categoryIds.isEmpty()) put("category_ids", "Chọn ít nhất một nhóm hàng.")
    }
    fun body(expectedVersion: Int? = null): String = JSONObject().apply {
        if (expectedVersion != null) put("expected_version", expectedVersion) else put("currency", currency)
        put("budget", budget.trim().toBigDecimal().stripTrailingZeros().toPlainString())
        put("selections", JSONArray(selections.map { JSONObject().put("retailer_id", it.retailerId ?: JSONObject.NULL)
            .put("store_id", it.storeId ?: JSONObject.NULL) }))
        put("category_ids", JSONArray(categoryIds.sorted()))
    }.toString()
    companion object {
        fun from(plan: ShoppingPlan) = PlanDraft(plan.budget.amount.toPlainString(), plan.budget.currency, plan.selections, plan.categoryIds)
    }
}

internal object PlanDecoders {
    private fun data(raw: String) = JSONObject(raw).getJSONObject("data")
    private fun cursor(d: JSONObject): String? = if (d.isNull("next_cursor")) null else d.getString("next_cursor")
    private inline fun <T> decode(block: () -> T): T = try { block() }
        catch (_: org.json.JSONException) { throw AuthFailure.InvalidResponse() }
        catch (_: IllegalArgumentException) { throw AuthFailure.InvalidResponse() }
        catch (_: InvalidShoppingResponse) { throw AuthFailure.InvalidResponse() }
        catch (_: java.time.format.DateTimeParseException) { throw AuthFailure.InvalidResponse() }
    private fun <T> items(d: JSONObject, block: (JSONObject) -> T): List<T> = d.getJSONArray("items").let { a -> (0 until a.length()).map { block(a.getJSONObject(it)) } }
    fun session(raw: String): ShoppingSession = decode { ShoppingContracts.session(data(raw)) }
    /** API-SESSION-09 returns {session, history}; the UI continues with the History. */
    fun completion(raw: String): ShoppingHistory = decode { ShoppingContracts.history(data(raw).getJSONObject("history")) }
    fun histories(raw: String): HistoryPage = decode { data(raw).let { HistoryPage(items(it, ShoppingContracts::history), cursor(it)) } }
    fun template(raw: String): ShoppingTemplate = decode { ShoppingContracts.template(data(raw)) }
    fun reuseRun(raw: String): ReuseRun = decode { ShoppingContracts.reuseRun(data(raw)) }
    fun itemProposal(raw: String): ItemProposal = decode { ShoppingContracts.itemProposal(data(raw)) }
    fun routeProposal(raw: String): RouteProposal = decode { ShoppingContracts.routeProposal(data(raw)) }
    fun comparisons(raw: String): ComparisonPage = decode { ShoppingContracts.comparisons(data(raw)) }
    fun baskets(raw: String): BasketComparison = decode { ShoppingContracts.baskets(data(raw)) }
    fun optimizationRun(raw: String): OptimizationRun = decode { ShoppingContracts.optimizationRun(data(raw)) }
    fun suggestionRun(raw: String): SuggestionRun = decode { ShoppingContracts.suggestionRun(data(raw)) }
    fun routeRun(raw: String): RouteRun = decode { ShoppingContracts.routeRun(data(raw)) }
    fun routeCandidates(raw: String): RouteCandidates = decode { ShoppingContracts.routeCandidates(data(raw)) }
    fun templates(raw: String): TemplatePage = decode { data(raw).let { TemplatePage(items(it, ShoppingContracts::template), cursor(it)) } }
    fun references(raw: String): PlanReferencePage = decode {
        val d = data(raw); val a = d.getJSONArray("items")
        PlanReferencePage((0 until a.length()).map { a.getJSONObject(it).let { p ->
            PlanReference(p.getString("id"), p.getString("name"), p.getString("status"),p.optJSONArray("retailer_ids")?.let {a->(0 until a.length()).map(a::getString)} ?: emptyList()) } }, cursor(d))
    }
    fun page(raw: String): PlanPage = decode {
        val d = data(raw); val a = d.getJSONArray("items")
        PlanPage((0 until a.length()).map { ShoppingContracts.decodePlan(a.getJSONObject(it).toString()) }, cursor(d))
    }
    fun view(raw: String): ShoppingPlanView = decode { ShoppingContracts.decodePlanView(data(raw).toString()) }
    fun review(raw: String): FinalizationReview = decode {
        val d = data(raw); val changed = d.getJSONArray("price_changed_item_ids")
        val view = ShoppingContracts.decodePlanView(d.getJSONObject("view").toString())
        FinalizationReview(d.getString("review_id").also { require(it.isNotBlank()) }, d.getInt("plan_version").also { require(it == view.plan.version) }, view,
            (0 until changed.length()).map(changed::getString).also { ids -> require(ids.all { id -> view.items.any { it.id == id } }) },
            d.getInt("store_count").also { require(it >= 0) }, d.getBoolean("can_finalize"))
    }
    fun store(raw: String): PlanStore = decode { storeObject(data(raw)) }
    private fun storeObject(s: JSONObject) = PlanStore(s.getString("id"), if (s.isNull("retailer_id")) null else s.getString("retailer_id"),
        s.getString("name"), if (s.isNull("address")) null else s.getString("address"), s.getString("visibility") == "PRIVATE",
        if (s.isNull("location")) null else ShoppingContracts.point(s.getJSONObject("location")), s.optInt("version", 1))
    fun storeCatalog(raw: String): StoreCatalogPage = decode {
        val d = data(raw); val warnings = d.getJSONArray("warnings")
        StoreCatalogPage(storeObject(d.getJSONObject("store")), items(d, ::storeProduct), cursor(d), (0 until warnings.length()).map { warnings.getJSONObject(it).getString("message") })
    }
    fun storeProductChange(raw: String): StoreProductChange = decode { data(raw).let { StoreProductChange(it.getInt("store_version"), storeProduct(it.getJSONObject("item"))) } }
    fun storeVersion(raw: String): Int = decode { data(raw).getInt("store_version") }
    private fun storeProduct(p: JSONObject): StoreProduct {
        val id = p.getString("id"); val name = p.getString("name"); val unit = p.getString("unit"); val category = p.getString("category_id")
        // A private product has no catalog Product; the add flow still needs its name and unit.
        val offer = if (p.isNull("offer")) null else ShoppingContracts.offer(p.getJSONObject("offer")).let { o ->
            o.copy(product = o.product ?: Product(id, name, category, unit, Quantity.parse("1"), null, null, null, null)) }
        return StoreProduct(id, name, !p.isNull("custom_name"), category, if (p.isNull("package_size")) null else p.getString("package_size"), unit,
            p.getString("status").also { require(it in setOf("ACTIVE", "INACTIVE")) } == "ACTIVE", offer)
    }
    /** `details.candidates` of 409 DUPLICATE_STORE. */
    fun candidates(json: String?): List<PlanStore> = decode { org.json.JSONArray(json ?: "[]").let { a -> (0 until a.length()).map { storeObject(a.getJSONObject(it)) } } }
    fun address(raw: String): AddressOption? = decode { data(raw).let { if (it.isNull("result")) null else address(it.getJSONObject("result")) } }
    private fun address(a: JSONObject): AddressOption {
        val point = ShoppingContracts.point(a.getJSONObject("location"))
        return AddressOption(if (a.isNull("formatted_address")) "%.5f, %.5f".format(Locale.ROOT, point.latitude, point.longitude) else a.getString("formatted_address"), point)
    }
    fun addresses(raw: String): List<AddressOption> = decode { items(data(raw).put("items", data(raw).getJSONArray("results")), ::address) }
    fun nearest(raw: String): List<NearestStore> = decode { items(data(raw).put("items", data(raw).getJSONArray("retailer_results"))) { n ->
        fun number(field: String) = if (n.isNull(field)) null else n.getDouble(field)
        NearestStore(n.getString("retailer_id"), if (n.isNull("store")) null else storeObject(n.getJSONObject("store")), number("distance_meters"), number("duration_seconds"),
            n.getString("estimate_kind").also { require(it in setOf("ROUTED", "STRAIGHT_LINE", "UNAVAILABLE")) }).also { require((it.store == null) == (it.kind == "UNAVAILABLE")) }
    } }
    fun stores(raw: String): PlanStorePage = decode {
        val d = data(raw); val m = d.getJSONObject("map"); val a = m.getJSONArray("stores")
        require(m.getString("status") in setOf("READY", "PARTIAL", "EMPTY"))
        val warnings = m.getJSONArray("warnings"); val attribution = m.getJSONArray("attribution")
        PlanStorePage((0 until a.length()).map { storeObject(a.getJSONObject(it)) }, cursor(d),
            (0 until warnings.length()).map { warnings.getJSONObject(it).getString("message") },
            (0 until attribution.length()).map { attribution.getJSONObject(it).getString("text") })
    }
}

fun planMoney(value: String, currency: String = "VND"): String = try {
    "${NumberFormat.getNumberInstance(Locale.forLanguageTag("vi-VN")).format(BigDecimal(value))} ${if (currency == "VND") "₫" else currency}"
} catch (_: NumberFormatException) { "—" }
fun planTitle(plan: ShoppingPlan): String = "Kế hoạch ${DateTimeFormatter.ofPattern("dd/MM/yyyy").withZone(ZoneId.systemDefault()).format(Instant.parse(plan.createdAt))}"
fun planStatus(state: PlanState): String = when (state) {
    PlanState.DRAFT -> "Bản nháp"; PlanState.LOADING_PRODUCTS -> "Đang tải sản phẩm"; PlanState.BROWSING_PRODUCTS -> "Đang chọn sản phẩm"
    PlanState.BUILDING_LIST -> "Đang lập danh sách"; PlanState.COMPARING -> "Đang so sánh"; PlanState.OPTIMIZING -> "Đang tối ưu"
    PlanState.FINALIZED -> "Đã chốt"; PlanState.IN_PROGRESS -> "Đang mua sắm"; PlanState.COMPLETED -> "Đã hoàn tất"
    PlanState.CANCELLED -> "Đã hủy"; PlanState.EXPIRED -> "Đã hết hạn"
}
