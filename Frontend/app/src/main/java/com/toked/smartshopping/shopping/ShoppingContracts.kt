package com.toked.smartshopping.shopping

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.math.BigDecimal
import java.time.Instant

data class Money(val currency: String, val amount: BigDecimal)
@JvmInline value class Quantity private constructor(val value: String) {
    fun decimal(): BigDecimal = value.toBigDecimal()
    companion object {
        fun parse(value: String): Quantity {
            require(value.length <= 128 && value.matches(Regex("[0-9]+(?:\\.[0-9]+)?")) && value.toBigDecimal().signum()>0)
            return Quantity(value)
        }
    }
}
enum class PlanState { DRAFT, LOADING_PRODUCTS, BROWSING_PRODUCTS, BUILDING_LIST, COMPARING, OPTIMIZING, FINALIZED, IN_PROGRESS, COMPLETED, CANCELLED, EXPIRED }
data class ShoppingWarning(val code: String, val message: String, val affectedIds: List<String>)
data class Selection(val retailerId: String?, val storeId: String?)
data class OfferRef(val kind: String, val id: String)
data class Product(val id: String, val name: String, val categoryId: String, val unit: String, val quantityStep: Quantity,
    val brandId: String?, val barcode: String?, val imageUrl: String?, val packageSize: BigDecimal?, val brandName:String?=null, val packageLabel:String?=null)
data class Offer(val ref: OfferRef, val version: String, val product: Product?, val storeProductId: String?, val retailerId: String?,
    val storeId: String?, val currency: String, val price: Money?, val source: String?, val observedAt: String?, val priceScope: String,
    val freshness: String, val stockStatus: String, val confidence: Double?, val listPrice: Money?, val promotion: String?, val unitPrice: Money?,
    val warnings: List<ShoppingWarning>)
data class BudgetSummary(val budget: Money, val selectedTotal: Money, val remainingBudget: Money, val complete: Boolean,
    val missingPriceItemIds: List<String>, val overBudgetAmount: Money, val warnings: List<ShoppingWarning>)
data class ShoppingItem(val id: String, val productId: String?, val customName: String?, val offerRef: OfferRef?, val quantity: Quantity,
    val unit: String, val priority: String, val selectedPriceSnapshot: Offer?, val subtotal: Money?)
data class ShoppingPlan(val id: String, val version: Int, val revision: Int, val status: PlanState, val budget: Money,
    val selections: List<Selection>, val categoryIds: List<String>, val maxStores: Int, val budgetSummary: BudgetSummary,
    val catalogStatus: String, val createdAt: String, val updatedAt: String)
data class ShoppingPlanView(val plan: ShoppingPlan, val items: List<ShoppingItem>, val currentFinalizedRevision: Int?,
    val activeRouteId: String?, val warnings: List<ShoppingWarning>)
/** Checklist line from the Session snapshot: name/price/store are what was finalized, not the live catalog. */
data class SessionItem(val id: String, val name: String, val retailerId: String?, val storeName: String?, val quantity: Quantity, val unit: String,
    val priority: String, val price: Money?, val status: String, val categoryId: String? = null, val productId: String? = null, val storeId: String? = null,
    val origin: String = "INITIAL_PLAN", val replacesId: String? = null)
data class ShoppingSession(val id: String, val version: Int, val planId: String, val status: String, val items: List<SessionItem>,
    val budget: BudgetSummary, val purchasedTotal: Money, val purchasedComplete: Boolean, val historyId: String?, val route: ShoppingRoute? = null)
data class GeoPoint(val latitude: Double, val longitude: Double)
data class MapArea(val west: Double, val south: Double, val east: Double, val north: Double)
/** ROUTE-01 stop; `retailerId` is null at the User's own store; `source` MANUAL means the User placed it because no branch was found. Times are estimates. */
data class RouteStop(val id: String, val sequence: Int, val retailerId: String?, val name: String, val address: String?, val location: GeoPoint,
    val source: String, val legMeters: Double, val legSeconds: Double, val storeId: String? = null)
data class ShoppingRoute(val id: String, val status: String, val stops: List<RouteStop>, val geometry: List<GeoPoint>, val distanceMeters: Double,
    val durationSeconds: Double, val missingRetailerIds: List<String>, val warnings: List<String>, val attribution: List<String>)
/** A branch near the start (`placeId` set) or a point the User placed (source MANUAL, no placeId). Distance is straight-line. */
data class BranchCandidate(val placeId: String?, val name: String, val address: String?, val location: GeoPoint, val distanceMeters: Double?, val source: String)
data class RetailerBranches(val retailerId: String, val name: String, val candidates: List<BranchCandidate>)
data class RouteCandidates(val retailers: List<RetailerBranches>, val radiusMeters: Int, val attribution: List<String>)
data class RouteRun(val id: String, val status: String, val route: ShoppingRoute?, val errorCode: String?, val error: String?, val missingRetailerIds: List<String>)
data class ShoppingHistory(val id: String, val planId: String, val items: List<SessionItem>, val total: Money, val complete: Boolean, val completedAt: String)
data class HistoryPage(val items: List<ShoppingHistory>, val nextCursor: String?)
data class TemplateItem(val id: String, val name: String, val quantity: Quantity, val unit: String, val priority: String)
data class ShoppingTemplate(val id: String, val version: Int, val name: String, val items: List<TemplateItem>, val createdAt: String)
data class TemplatePage(val items: List<ShoppingTemplate>, val nextCursor: String?)
/** COMPARE-01: same name words at several chains. `unit` (kg/l) labels unitPrice; `cheapestId` is null when prices are not comparable. */
data class ComparisonGroup(val name: String, val offers: List<Offer>, val equivalent: Boolean, val unit: String?, val cheapestId: String?)
data class ComparisonPage(val groups: List<ComparisonGroup>, val nextCursor: String?)
/** API-SESSION-04: nothing in the Session has changed yet. */
data class ItemProposal(val id: String, val inputVersion: Int, val routeRequired: Boolean, val warnings: List<ShoppingWarning>)
/** API-ROUTE-04: deltas compare with what is left of the current route. */
data class RouteProposal(val id: String, val route: ShoppingRoute?, val metersDelta: Double?, val secondsDelta: Double?, val error: String?)
/** API-TEMPLATE-06 match. EQUIVALENT candidates need the User's explicit choice; MISSING stays a need without a price. */
data class ReuseMatch(val templateItemId: String, val type: String, val candidates: List<Offer>)
data class ReuseRun(val id: String, val planId: String, val status: String, val items: List<TemplateItem>, val matches: List<ReuseMatch>, val error: String?)
/** API-COMPARE-02: `total` is null while an item has no usable price at this place. */
data class Basket(val selection: Selection, val subtotal: BigDecimal, val total: BigDecimal?, val matched: Int, val required: Int, val missingItemIds: List<String>)
data class BasketComparison(val baskets: List<Basket>, val warnings: List<String>) {
    /** Only complete baskets compete, and one alone has nothing to be cheaper than. */
    val cheapest: BigDecimal? get() = baskets.mapNotNull { it.total }.takeIf { it.size > 1 }?.minOrNull()
}
data class OptimizationAction(val id: String, val kind: String, val itemId: String, val quantity: Quantity?, val reason: String, val essential: Boolean)
/** `offers` is each remaining item's price in this option; `savings` is negative when it costs more than the current List. */
data class OptimizationOption(val id: String, val rank: Int, val actions: List<OptimizationAction>, val offers: Map<String, Offer?>, val summary: BudgetSummary,
    val savings: BigDecimal?, val storeCount: Int, val meters: Double?, val seconds: Double?, val assumptions: List<String>)
data class OptimizationRun(val id: String, val options: List<OptimizationOption>, val warnings: List<String>)
/** API-SUGGEST-01: `impact` is what choosing it adds to the List's total. */
data class Suggestion(val id: String, val offer: Offer, val quantity: Quantity, val priority: String, val reason: String, val impact: BigDecimal, val warnings: List<ShoppingWarning>)
data class SuggestionRun(val id: String, val suggestions: List<Suggestion>, val warnings: List<String>)
class InvalidShoppingResponse : Exception("Invalid shopping response")

/** Decodes server totals; Android never replaces them with a separate budget calculation. */
object ShoppingContracts {
    fun decodePlanView(raw: String): ShoppingPlanView = try {
        val data = JSONObject(raw)
        val p = data.getJSONObject("plan")
        val plan = decodePlanObject(p)
        val currency = plan.budget.currency
        val revision = plan.revision
        val summary = plan.budgetSummary
        val items = array(data,"items") { item ->
            require(item.has("selected_price_snapshot") && item.has("offer_ref") && item.has("subtotal"))
            val snapshot = if (item.isNull("selected_price_snapshot")) null else offer(item.getJSONObject("selected_price_snapshot"))
            require(snapshot==null || snapshot.currency==currency)
            val ref = if (item.isNull("offer_ref")) null else ref(item.getJSONObject("offer_ref"))
            require(ref==snapshot?.ref)
            val subtotal = if (item.isNull("subtotal")) null else money(item,"subtotal",currency)
            require((snapshot?.price==null)==(subtotal==null))
            val productId=optional(item,"product_id");val custom=optional(item,"custom_name")
            require((productId==null)!=(custom==null))
            ShoppingItem(text(item,"id"),productId,custom,ref,Quantity.parse(text(item,"quantity")),text(item,"unit"),
                text(item,"priority").also { require(it in setOf("ESSENTIAL","RECOMMENDED","OPTIONAL")) },snapshot,subtotal)
        }
        require(items.map { it.id }.distinct().size==items.size)
        require(items.filter { it.subtotal==null }.map { it.id }.toSet()==summary.missingPriceItemIds.toSet())
        require(data.has("current_finalized_revision"))
        val current = if (data.isNull("current_finalized_revision")) null else integer(data,"current_finalized_revision").also { require(it>0 && it==revision) }
        ShoppingPlanView(plan,items,current,optional(data,"active_route_id"),warnings(data))
    } catch (_: JSONException) { throw InvalidShoppingResponse() }
      catch (_: IllegalArgumentException) { throw InvalidShoppingResponse() }
      catch (_: java.time.format.DateTimeParseException) { throw InvalidShoppingResponse() }

    fun decodePlan(raw: String): ShoppingPlan = try { decodePlanObject(JSONObject(raw)) }
        catch (_: JSONException) { throw InvalidShoppingResponse() }
        catch (_: IllegalArgumentException) { throw InvalidShoppingResponse() }
        catch (_: java.time.format.DateTimeParseException) { throw InvalidShoppingResponse() }

    private fun decodePlanObject(p: JSONObject): ShoppingPlan {
        val currency = text(p,"currency")
        val max = integer(p,"max_stores").also { require(it in 1..3) }
        val version = integer(p,"version").also { require(it>0) }
        val revision = integer(p,"revision").also { require(it>=0) }
        val budget = money(p,"budget",currency).also { require(it.amount.signum()>0) }
        val summary = summary(p.getJSONObject("budget_summary"),currency)
        require(summary.budget.amount.compareTo(budget.amount)==0)
        val selections = array(p,"selections") { s -> Selection(optional(s,"retailer_id"),optional(s,"store_id")).also { require(it.retailerId!=null || it.storeId!=null) } }
        require(selections.isNotEmpty() && selections.size<=max && selections.distinct().size==selections.size)
        val categories = strings(p.getJSONArray("category_ids")).also { require(it.isNotEmpty()) }
        return ShoppingPlan(text(p,"id"),version,revision,PlanState.valueOf(text(p,"status")),budget,selections,categories,max,summary,
            text(p,"catalog_status").also { require(it in setOf("LOADING","READY","PARTIAL","EMPTY","FAILED")) },timestamp(p,"created_at"),timestamp(p,"updated_at"))
    }

    // Session/History/Template decoders throw raw JSON/argument errors; PlanDecoders maps them to InvalidResponse.
    internal fun session(json: JSONObject): ShoppingSession {
        val budget = json.getJSONObject("active_budget"); val currency = text(budget,"currency")
        return ShoppingSession(text(json,"id"),integer(json,"version").also { require(it>0) },text(json,"plan_id"),
            text(json,"status").also { require(it in setOf("IN_PROGRESS","COMPLETED","CANCELLED")) },sessionItems(json,"items",currency),
            summary(budget,currency),money(json,"purchased_total",currency),flag(json,"purchased_total_complete"),optional(json,"history_id"),
            if (json.isNull("active_route")) null else route(json.getJSONObject("active_route")))
    }
    internal fun point(o: JSONObject) = GeoPoint(o.getDouble("latitude").also { require(it in -90.0..90.0) }, o.getDouble("longitude").also { require(it in -180.0..180.0) })
    internal fun routeCandidates(json: JSONObject) = RouteCandidates(array(json,"retailers") { r ->
        RetailerBranches(text(r,"retailer_id"),text(r,"name"),array(r,"candidates") { c ->
            BranchCandidate(optional(c,"place_id"),text(c,"name"),optional(c,"address"),point(c.getJSONObject("location")),
                if (c.isNull("distance_meters")) null else c.getDouble("distance_meters"),text(c,"source"))
        })
    }.also { list -> require(list.map { it.retailerId }.distinct().size == list.size) },integer(json,"radius_meters"),array(json,"attribution") { text(it,"text") })
    internal fun route(json: JSONObject): ShoppingRoute {
        val geometry = json.getJSONArray("geometry").let { a -> (0 until a.length()).map { a.getJSONArray(it).let { p -> GeoPoint(p.getDouble(1), p.getDouble(0)) } } }
        val stops = array(json,"stops") { s -> RouteStop(text(s,"id"),integer(s,"sequence"),optional(s,"retailer_id"),text(s,"name"),optional(s,"address"),
            point(s.getJSONObject("location")),text(s,"source"),s.getDouble("leg_distance_meters"),s.getDouble("leg_duration_seconds"),optional(s,"store_id")) }
        require(stops.isNotEmpty() && stops.map { it.sequence } == (1..stops.size).toList())
        return ShoppingRoute(text(json,"id"),text(json,"status").also { require(it in setOf("READY","ACTIVE","COMPLETED","INVALIDATED")) },stops,geometry,
            json.getDouble("distance_meters"),json.getDouble("duration_seconds"),strings(json.getJSONArray("missing_retailer_ids")),
            array(json,"warnings") { text(it,"message") },array(json,"attribution") { text(it,"text") })
    }
    internal fun routeRun(json: JSONObject): RouteRun {
        val status = text(json,"status").also { require(it in setOf("SUCCEEDED","FAILED","INVALIDATED")) }
        val route = if (json.isNull("result")) null else route(json.getJSONObject("result"))
        require((status == "SUCCEEDED") == (route != null))
        val error = if (json.isNull("error")) null else json.getJSONObject("error")
        return RouteRun(text(json,"id"),status,route,error?.let { text(it,"code") },error?.let { text(it,"message") },strings(json.getJSONArray("missing_retailer_ids")))
    }
    internal fun comparisons(json: JSONObject) = ComparisonPage(array(json,"groups") { g ->
        ComparisonGroup(text(g.getJSONObject("product"),"name"),array(g,"offers") { offer(it) }.also { require(it.isNotEmpty()) },
            text(g,"match_type").also { require(it in setOf("EXACT","EQUIVALENT","UNMATCHED")) }!="EXACT",optional(g,"unit_price_unit"),optional(g,"cheapest_offer_id"))
    },optional(json,"next_cursor"))
    internal fun baskets(json: JSONObject) = BasketComparison(array(json,"baskets") { b ->
        val coverage = b.getJSONObject("coverage")
        Basket(b.getJSONObject("selection").let { Selection(optional(it,"retailer_id"),optional(it,"store_id")) },decimal(text(b,"known_subtotal"),false),
            optional(b,"total")?.let { decimal(it,false) },integer(coverage,"matched"),integer(coverage,"required"),strings(b.getJSONArray("missing_item_ids")))
            .also { require((it.total!=null)==it.missingItemIds.isEmpty() && it.required-it.matched==it.missingItemIds.size) }
    },array(json,"warnings") { text(it,"message") })
    internal fun optimizationRun(json: JSONObject): OptimizationRun {
        require(text(json,"status")=="SUCCEEDED")
        val result = json.getJSONObject("result")
        return OptimizationRun(text(json,"id"),array(result,"options") { o ->
            val actions = array(o,"actions") { a -> OptimizationAction(text(a,"id"),text(a,"kind").also { require(it in setOf("REMOVE_ITEM","REDUCE_QUANTITY","REPLACE_OFFER","REALLOCATE_STORE")) },
                text(a,"item_id"),optional(a,"quantity")?.let(Quantity::parse),text(a,"reason"),flag(a,"requires_essential_confirmation")) }
            require(actions.isNotEmpty() && actions.map { it.id }.distinct().size==actions.size)
            val summary = o.getJSONObject("budget_summary")
            fun number(field: String) = if (o.isNull(field)) null else o.getDouble(field)
            OptimizationOption(text(o,"id"),integer(o,"rank"),actions,
                array(o,"allocations") { text(it,"item_id") to if (it.isNull("price_snapshot")) null else offer(it.getJSONObject("price_snapshot")) }.toMap(),
                summary(summary,text(summary,"currency")),optional(o,"savings")?.let { decimal(it,true) },integer(o,"store_count"),number("distance_meters"),number("duration_seconds"),strings(o.getJSONArray("assumptions")))
        },array(result,"warnings") { text(it,"message") })
    }
    internal fun suggestionRun(json: JSONObject): SuggestionRun {
        require(text(json,"status")=="SUCCEEDED")
        val result = json.getJSONObject("result")
        return SuggestionRun(text(json,"id"),array(result,"suggestions") { s ->
            Suggestion(text(s,"id"),offer(s.getJSONObject("offer")),Quantity.parse(text(s,"quantity")),text(s,"priority"),text(s,"reason"),decimal(text(s,"budget_impact"),false),warnings(s))
        },array(result,"warnings") { text(it,"message") })
    }
    internal fun itemProposal(json: JSONObject) = ItemProposal(text(json,"id"),integer(json,"input_version"),flag(json,"route_recalculation_required"),warnings(json))
    internal fun routeProposal(json: JSONObject): RouteProposal {
        val ready = text(json,"status").also { require(it in setOf("READY","FAILED")) }=="READY"
        fun delta(field: String) = if (json.isNull(field)) null else json.getDouble(field)
        return RouteProposal(text(json,"id"),if (ready) route(json.getJSONObject("proposed_route")) else null,delta("distance_delta_meters"),delta("duration_delta_seconds"),
            if (json.isNull("error")) null else text(json.getJSONObject("error"),"message")).also { require(ready==(it.error==null)) }
    }
    internal fun history(json: JSONObject): ShoppingHistory {
        val currency = text(json,"currency")
        return ShoppingHistory(text(json,"id"),text(json,"plan_id"),sessionItems(json,"final_items",currency),money(json,"final_purchased_total",currency),
            flag(json,"is_complete"),timestamp(json,"completed_at"))
    }
    private fun sessionItems(json: JSONObject, field: String, currency: String): List<SessionItem> = array(json,field) { item ->
        val snapshot = if (item.isNull("selected_price_snapshot")) null else offer(item.getJSONObject("selected_price_snapshot"))
        require(snapshot==null || snapshot.currency==currency)
        val name = if (item.isNull("product_snapshot")) text(item,"custom_name") else text(item.getJSONObject("product_snapshot"),"name")
        SessionItem(text(item,"id"),name,optional(item,"retailer_id"),if (item.isNull("store_snapshot")) null else text(item.getJSONObject("store_snapshot"),"name"),
            Quantity.parse(text(item,"quantity")),text(item,"unit"),priority(item),snapshot?.price,
            text(item,"status").also { require(it in setOf("PENDING","PURCHASED","REMOVED_BY_USER","REPLACED","SKIPPED_AT_COMPLETION")) },optional(item,"category_id"),optional(item,"product_id"),
            if (item.isNull("store_snapshot")) null else text(item.getJSONObject("store_snapshot"),"id"),
            text(item,"origin").also { require(it in setOf("INITIAL_PLAN","ADDED_DURING_SHOPPING","REPLACEMENT")) },optional(item,"replaces_session_item_id"))
    }.also { items -> require(items.map { it.id }.distinct().size==items.size) }
    internal fun template(json: JSONObject) = ShoppingTemplate(text(json,"id"),integer(json,"version").also { require(it>0) },text(json,"name"),
        array(json,"items") { TemplateItem(text(it,"id"),text(it,"name"),Quantity.parse(text(it,"quantity")),text(it,"unit"),priority(it)) }.also { require(it.isNotEmpty()) },
        timestamp(json,"created_at"))
    internal fun reuseRun(json: JSONObject): ReuseRun {
        val items = array(json,"items") { TemplateItem(text(it,"id"),text(it,"name"),Quantity.parse(text(it,"quantity")),text(it,"unit"),priority(it)) }
        val status = text(json,"status").also { require(it in setOf("QUEUED","RUNNING","SUCCEEDED","FAILED","INVALIDATED")) }
        val matches = if (json.isNull("result")) emptyList() else array(json.getJSONObject("result"),"matches") { m ->
            ReuseMatch(text(m,"template_item_id").also { id -> require(items.any { it.id==id }) },
                text(m,"match_type").also { require(it in setOf("EXACT","EQUIVALENT","MISSING")) },array(m,"candidate_offers") { offer(it) })
        }
        require(status!="SUCCEEDED" || matches.isNotEmpty())
        return ReuseRun(text(json,"id"),text(json,"resource_id"),status,items,matches,
            if (json.isNull("error")) null else text(json.getJSONObject("error"),"message"))
    }
    private fun priority(json: JSONObject) = text(json,"priority").also { require(it in setOf("ESSENTIAL","RECOMMENDED","OPTIONAL")) }
    private fun flag(json: JSONObject, field: String) = json.get(field) as? Boolean ?: throw JSONException("Expected boolean")

    private fun summary(json: JSONObject, currency: String): BudgetSummary {
        require(text(json,"currency")==currency)
        val missing=strings(json.getJSONArray("missing_price_item_ids"))
        val complete=json.get("is_complete") as? Boolean ?: throw JSONException("Expected boolean")
        require(complete==missing.isEmpty())
        return BudgetSummary(money(json,"budget",currency),money(json,"selected_total",currency),money(json,"remaining_budget",currency,true),
            complete,missing,money(json,"over_budget_amount",currency),warnings(json))
    }
    internal fun offer(json: JSONObject): Offer {
        require(json.has("product") && json.has("confidence"))
        val currency=text(json,"currency")
        val product=if (json.isNull("product")) null else json.getJSONObject("product").let { p ->
            Product(text(p,"id"),text(p,"name"),text(p,"category_id"),text(p,"unit"),Quantity.parse(text(p,"quantity_step")),
                optional(p,"brand_id"),optional(p,"barcode"),optional(p,"image_url"),optional(p,"package_size")?.let { decimal(it,false) },
                if(p.has("brand_name")) optional(p,"brand_name") else null, if(p.has("package_label")) optional(p,"package_label") else null)
        }
        fun optionalMoney(field: String): Money? { require(json.has(field)); return if (json.isNull(field)) null else money(json,field,currency) }
        return Offer(ref(json.getJSONObject("ref")),text(json,"version"),product,optional(json,"store_product_id"),optional(json,"retailer_id"),
            optional(json,"store_id"),currency,optionalMoney("price"),optional(json,"source"),optional(json,"observed_at")?.also { Instant.parse(it) },
            text(json,"price_scope").also { require(it in setOf("RETAILER","STORE","USER_ENTERED")) },
            text(json,"freshness").also { require(it in setOf("FRESH","STALE","EXPIRED","UNKNOWN")) },
            text(json,"stock_status").also { require(it in setOf("IN_STOCK","OUT_OF_STOCK","UNKNOWN")) },
            if(json.isNull("confidence")) null else json.getDouble("confidence").also { require(it in 0.0..1.0) },
            optionalMoney("list_price"),optional(json,"promotion"),optionalMoney("unit_price"),warnings(json))
    }
    private fun ref(json: JSONObject) = OfferRef(text(json,"kind").also { require(it in setOf("CATALOG","PRIVATE")) },text(json,"id"))
    private fun money(json: JSONObject, field: String, currency: String, signed: Boolean = false): Money {
        require(currency.matches(Regex("[A-Z]{3}")))
        return Money(currency,decimal(text(json,field),signed))
    }
    private fun decimal(value: String, signed: Boolean): BigDecimal {
        require(value.length<=128 && value.matches(Regex(if(signed) "-?[0-9]+(?:\\.[0-9]+)?" else "[0-9]+(?:\\.[0-9]+)?")))
        return value.toBigDecimal()
    }
    private fun text(json: JSONObject, field: String) = (json.get(field) as? String)?.also { require(it.isNotBlank()) } ?: throw JSONException("Expected string")
    private fun optional(json: JSONObject, field: String): String? { require(json.has(field)); return if(json.isNull(field)) null else text(json,field) }
    private fun integer(json: JSONObject, field: String): Int {
        val value=json.get(field)
        require(value is Int || value is Long)
        val number=(value as Number).toLong()
        require(number in Int.MIN_VALUE..Int.MAX_VALUE)
        return number.toInt()
    }
    private fun timestamp(json: JSONObject, field: String) = text(json,field).also { Instant.parse(it) }
    private fun strings(array: JSONArray) = (0 until array.length()).map { (array.get(it) as? String)?.also { s -> require(s.isNotBlank()) } ?: throw JSONException("Expected string") }
    private fun <T> array(json: JSONObject, field: String, block: (JSONObject)->T): List<T> = json.getJSONArray(field).let { a -> (0 until a.length()).map { block(a.getJSONObject(it)) } }
    private fun warnings(json: JSONObject) = array(json,"warnings") { ShoppingWarning(text(it,"code"),text(it,"message"),strings(it.getJSONArray("affected_ids"))) }
}
