package com.toked.smartshopping.backend.shopping

import kotlinx.serialization.Serializable

@Serializable enum class PlanStatus { DRAFT, LOADING_PRODUCTS, BROWSING_PRODUCTS, BUILDING_LIST, COMPARING, OPTIMIZING, FINALIZED, IN_PROGRESS, COMPLETED, CANCELLED, EXPIRED }
@Serializable enum class Priority { ESSENTIAL, RECOMMENDED, OPTIONAL }
@Serializable enum class OfferKind { CATALOG, PRIVATE }
@Serializable enum class PriceScope { RETAILER, STORE, USER_ENTERED }
@Serializable enum class Freshness { FRESH, STALE, EXPIRED, UNKNOWN }
@Serializable enum class StockStatus { IN_STOCK, OUT_OF_STOCK, UNKNOWN }
@Serializable enum class CatalogStatus { LOADING, READY, PARTIAL, EMPTY, FAILED }
@Serializable enum class ItemOutcome { PENDING, PURCHASED, REMOVED_BY_USER, REPLACED, SKIPPED_AT_COMPLETION }
@Serializable enum class ItemOrigin { INITIAL_PLAN, ADDED_DURING_SHOPPING, REPLACEMENT }
@Serializable data class ShoppingWarning(val code: String, val message: String, val affected_ids: List<String> = emptyList())
@Serializable data class Selection(val retailer_id: String? = null, val store_id: String? = null)
@Serializable data class OfferRef(val kind: OfferKind, val id: String)
@Serializable data class Product(
    val id: String, val name: String, val category_id: String, val unit: String, val quantity_step: String,
    val brand_id: String? = null, val barcode: String? = null, val image_url: String? = null, val package_size: String? = null,
    val brand_name: String? = null, val package_label: String? = null,
)
@Serializable data class Coordinate(val latitude: Double, val longitude: Double)
@Serializable data class StoreSnapshot(
    val id: String, val version: Int, val retailer_id: String?, val name: String, val address: String?,
    val location: Coordinate?, val source: String, val visibility: String, val can_edit: Boolean = false,
)
@Serializable data class Offer(
    val ref: OfferRef, val version: String, val product: Product? = null, val store_product_id: String? = null,
    val retailer_id: String? = null, val store_id: String? = null, val price: String? = null, val currency: String,
    val source: String? = null, val observed_at: String? = null, val price_scope: PriceScope,
    val freshness: Freshness = Freshness.UNKNOWN, val stock_status: StockStatus = StockStatus.UNKNOWN,
    val confidence: Double? = null, val list_price: String? = null, val promotion: String? = null,
    val unit_price: String? = null, val warnings: List<ShoppingWarning> = emptyList(),
)
/** API-STORE-04..09. For a chain Store the rows come from the read-only catalog and `id` is the offer id. */
@Serializable data class StoreProduct(
    val id: String, val store_id: String, val product_id: String?, val custom_name: String?, val name: String, val category_id: String,
    val package_size: String?, val unit: String, val status: String, val offer: Offer?, val store_version: Int,
)
@Serializable data class StoreCatalog(val store: StoreSnapshot, val items: List<StoreProduct>, val next_cursor: String?, val status: CatalogStatus,
    val warnings: List<ShoppingWarning>)
@Serializable data class StoreProductChange(val store_version: Int, val item: StoreProduct)
@Serializable data class StoreProductRemoval(val store_version: Int, val removed_product_id: String)
@Serializable data class BudgetSummary(
    val currency: String, val budget: String, val selected_total: String, val remaining_budget: String,
    val is_complete: Boolean, val missing_price_item_ids: List<String>, val over_budget_amount: String,
    val warnings: List<ShoppingWarning> = emptyList(),
)
@Serializable data class ShoppingItem(
    val id: String, val product_id: String?, val custom_name: String?, val offer_ref: OfferRef?,
    val quantity: String, val unit: String, val priority: Priority, val selected_price_snapshot: Offer?, val subtotal: String?,
)
@Serializable data class Plan(
    val id: String, val version: Int, val revision: Int, val status: PlanStatus, val currency: String, val budget: String,
    val selections: List<Selection>, val category_ids: List<String>, val max_stores: Int,
    val budget_summary: BudgetSummary, val catalog_status: CatalogStatus, val created_at: String, val updated_at: String,
)
@Serializable data class PlanView(
    val plan: Plan, val items: List<ShoppingItem>, val current_finalized_revision: Int?,
    val active_route_id: String? = null, val warnings: List<ShoppingWarning> = emptyList(),
)
@Serializable data class Allocation(
    val item_id: String, val offer_ref: OfferRef?, val store_id: String?, val retailer_id: String?,
    val quantity: String, val price_snapshot: Offer?, val subtotal: String?,
)
/**
 * API-FINAL-01. Stateless: review_id is a digest of the reviewed items and Plan version, so finalize recomputes it and any
 * later price/version change invalidates the review. `view` carries items/totals with current catalog prices applied.
 */
@Serializable data class FinalizationReview(
    val review_id: String, val plan_version: Int, val view: PlanView, val price_changed_item_ids: List<String>,
    val store_count: Int, val can_finalize: Boolean,
)
/** API-FINAL-02 result. */
@Serializable data class FinalizedPlan(
    val plan: Plan, val revision: Int, val finalized_at: String, val allocations: List<Allocation>,
    val price_snapshots: List<Offer>, val budget_summary: BudgetSummary, val warnings: List<ShoppingWarning>,
)
/** Persistence payload, distinct from the FinalizedPlan HTTP result. Never hydrate from live catalog on read. */
@Serializable data class RevisionSnapshot(
    val plan: Plan, val items: List<ShoppingItem>, val products: List<Product>, val stores: List<StoreSnapshot>,
    val allocations: List<Allocation>, val finalized_at: String,
)
@Serializable data class SessionItemSnapshot(
    val id: String, val source_item_id: String?, val product_id: String?, val product_snapshot: Product?, val custom_name: String?,
    val category_id: String?, val offer_ref: OfferRef?, val retailer_id: String?, val store_id: String?,
    val store_snapshot: StoreSnapshot?, val quantity: String, val unit: String, val priority: Priority,
    val selected_price_snapshot: Offer?, val status: ItemOutcome, val origin: ItemOrigin, val replaces_session_item_id: String? = null,
)
@Serializable data class DraftInput(val budget: String, val currency: String, val selections: List<Selection>, val category_ids: List<String>)
@Serializable data class HistorySnapshot(
    val id: String, val session_id: String, val plan_id: String, val plan_revision: Int,
    val initial_items: List<SessionItemSnapshot>, val final_items: List<SessionItemSnapshot>,
    val final_purchased_total: String, val is_complete: Boolean, val missing_purchased_price_item_ids: List<String>,
    val currency: String, val completed_at: String, val warnings: List<ShoppingWarning>,
)
/** API-SESSION-01..03. active_route is null when the Session started without a route; totals are computed from the immutable item snapshots. */
@Serializable data class SessionView(
    val id: String, val version: Int, val plan_id: String, val plan_revision: Int, val status: String,
    val items: List<SessionItemSnapshot>, val active_route: kotlinx.serialization.json.JsonObject? = null, val active_budget: BudgetSummary,
    val purchased_total: String, val purchased_total_complete: Boolean, val missing_purchased_price_item_ids: List<String>,
    val history_id: String?, val warnings: List<ShoppingWarning> = emptyList(),
)
/** API-SESSION-09 result. */
@Serializable data class CompletionResult(val session: SessionView, val history: HistorySnapshot)
/** `name` is a display hint captured when the template was saved; it is never a current catalog name or price. */
@Serializable data class TemplateItem(
    val id: String, val product_id: String?, val custom_name: String?, val name: String,
    val quantity: String, val unit: String, val priority: Priority,
)
@Serializable data class Template(
    val id: String, val version: Int, val name: String, val source_plan_id: String?, val source_history_id: String?,
    val items: List<TemplateItem>, val created_at: String,
)
/** EQUIVALENT = same name words (shopping_match_key, V16), possibly another size; it always needs the User's confirmation. */
@Serializable enum class MatchType { EXACT, EQUIVALENT, MISSING }
@Serializable data class TemplateMatch(val template_item_id: String, val match_type: MatchType, val candidate_offers: List<Offer>, val requires_confirmation: Boolean)
@Serializable data class TemplateReuseResult(val plan: Plan, val matches: List<TemplateMatch>, val warnings: List<ShoppingWarning> = emptyList())
@Serializable data class RunError(val code: String, val message: String)
/** API-TEMPLATE-05/06 Run. `items` is the template copy the matches refer to (not in the generic Run DTO; needed to show names). */
@Serializable data class TemplateReuseRun(
    val id: String, val kind: String = "TEMPLATE_REUSE", val resource_id: String, val status: String, val input_version: Int,
    val result: TemplateReuseResult?, val error: RunError?, val created_at: String, val expires_at: String, val items: List<TemplateItem>,
)
/** API-COMPARE-02. `total` is null while an item has no usable price there; such a basket is never the cheapest. */
@Serializable data class BasketCoverage(val matched: Int, val required: Int)
@Serializable data class Basket(val selection: Selection, val known_subtotal: String, val total: String?, val is_complete: Boolean, val coverage: BasketCoverage,
    val missing_item_ids: List<String>, val allocations: List<Allocation>)
@Serializable data class BasketComparison(val input_version: Int, val baskets: List<Basket>, val warnings: List<ShoppingWarning>)
/** Declared in the order UC-16 shows them. REPLACE_OFFER stays at the same place, REALLOCATE_STORE buys the same goods elsewhere. */
@Serializable enum class ActionKind { REMOVE_ITEM, REDUCE_QUANTITY, REPLACE_OFFER, REALLOCATE_STORE }
@Serializable data class OptimizationAction(val id: String, val kind: ActionKind, val item_id: String, val quantity: String?, val offer_ref: OfferRef?,
    val reason: String, val requires_essential_confirmation: Boolean)
/** `savings` is negative when the option costs more than the current list (fewer stops). Travel never enters the money totals. */
@Serializable data class OptimizationOption(val id: String, val mode: String, val rank: Int, val actions: List<OptimizationAction>, val allocations: List<Allocation>,
    val budget_summary: BudgetSummary, val savings: String?, val store_count: Int, val distance_meters: Double?, val duration_seconds: Double?,
    val assumptions: List<String>, val warnings: List<ShoppingWarning> = emptyList())
@Serializable data class OptimizationResult(val input_version: Int, val options: List<OptimizationOption>, val warnings: List<ShoppingWarning>)
/** API-SUGGEST-01. Only catalog offers of the Plan's places; `reason` says why it is suggested, `budget_impact` is price × quantity. */
@Serializable data class Suggestion(val id: String, val offer_ref: OfferRef, val expected_offer_version: String, val product: Product, val quantity: String, val priority: Priority,
    val reason: String, val budget_impact: String, val warnings: List<ShoppingWarning>, val offer: Offer)
@Serializable data class SuggestionResult(val suggestions: List<Suggestion>, val input_version: Int, val warnings: List<ShoppingWarning> = emptyList())
/** Run of kind OPTIMIZATION or SUGGESTION. It is computed before the 202 answer, so it never waits in QUEUED. */
@Serializable data class PlanRun(val id: String, val kind: String, val resource_id: String, val status: String, val input_version: Int,
    val result: kotlinx.serialization.json.JsonObject?, val error: RunError? = null, val created_at: String, val expires_at: String)
/** ROUTE-01. `source` is GEOAPIFY:<place_id>, PLAN_STORE, PRIVATE_STORE or MANUAL (a point the User placed for a retailer with no branch found). */
@Serializable data class RouteStop(
    val id: String, val sequence: Int, val retailer_id: String?, val store_id: String?, val name: String, val address: String?,
    val location: Coordinate, val source: String, val leg_distance_meters: Double, val leg_duration_seconds: Double,
) {
    /** Where the stop's items are bought: the chain, or the User's own Store (which has no retailer). */
    val place: String get() = retailer_id ?: store_id!!
}
/** `geometry` is the [longitude, latitude] path; times are estimates without live traffic. */
@Serializable data class RouteView(
    val id: String, val plan_id: String, val plan_revision: Int, val status: String, val travel_mode: String,
    val start_location: Coordinate, val stops: List<RouteStop>, val geometry: List<List<Double>>,
    val distance_meters: Double, val duration_seconds: Double, val missing_retailer_ids: List<String>,
    val warnings: List<ShoppingWarning>, val attribution: List<StoreAttribution>, val created_at: String,
)
/** A stop the User fixed: a branch picked from the candidates (place_id set) or a point placed on the map. Display text only, never a price. */
data class ChosenStop(val location: Coordinate, val placeId: String? = null, val name: String? = null, val address: String? = null)
@Serializable data class RouteCandidate(val place_id: String?, val store_id: String?, val name: String, val address: String?,
    val location: Coordinate, val distance_meters: Double?, val source: String)
/** `retailer_id` is the private Store's id when the place is not a chain. */
@Serializable data class RetailerCandidates(val retailer_id: String, val name: String, val candidates: List<RouteCandidate>)
/** Branches near the start for each retailer of the finalized Plan, nearest first (straight-line distance from the provider). */
@Serializable data class RouteCandidates(val retailers: List<RetailerCandidates>, val radius_meters: Int, val attribution: List<StoreAttribution>)
/** API-MAP-01/02. `provider_place_id` identifies an address, never a Store. */
@Serializable data class AddressResult(val formatted_address: String?, val location: Coordinate, val provider_place_id: String?, val confidence: Double?)
@Serializable data class GeocodeResult(val results: List<AddressResult>, val attribution: List<StoreAttribution>)
@Serializable data class ReverseGeocodeResult(val result: AddressResult?, val attribution: List<StoreAttribution>)
/** API-MAP-04. ROUTED has road distance and time; STRAIGHT_LINE has only a straight distance; UNAVAILABLE has no store. */
@Serializable data class NearestRetailerStore(val retailer_id: String, val store: StoreSnapshot?, val distance_meters: Double?,
    val duration_seconds: Double?, val estimate_kind: String)
@Serializable data class NearestStoreResult(val retailer_results: List<NearestRetailerStore>, val warnings: List<ShoppingWarning>, val attribution: List<StoreAttribution>)
/** API-ROUTE-01/02 Run. A FAILED run still names the retailers without a branch so the User can place them. */
@Serializable data class RouteRun(
    val id: String, val kind: String = "ROUTE", val resource_id: String, val status: String, val input_version: Int,
    val result: RouteView?, val error: RunError?, val missing_retailer_ids: List<String>, val created_at: String, val expires_at: String,
)
/** API-COMPARE-01. `unit_price_unit` (kg/l) labels the offers' unit_price; `cheapest_offer_id` is null when prices are not comparable. */
@Serializable data class ComparisonGroup(
    val product: Product, val offers: List<Offer>, val match_type: String, val match_confidence: Double?, val requires_confirmation: Boolean,
    val unit_price_unit: String?, val cheapest_offer_id: String?,
)
@Serializable data class ProductComparison(val groups: List<ComparisonGroup>, val next_cursor: String?, val warnings: List<ShoppingWarning> = emptyList())
@Serializable enum class ChangeKind { ADD, REPLACE }
/** API-SESSION-04/05. The place comes from the offer: catalog prices are chain-wide, so store_id is usually null. */
@Serializable data class ItemChangeProposal(
    val id: String, val session_id: String, val input_version: Int, val kind: ChangeKind, val item_id: String?, val offer_ref: OfferRef,
    val expected_offer_version: String, val retailer_id: String?, val store_id: String?, val quantity: String, val priority: Priority,
    val route_recalculation_required: Boolean, val expires_at: String, val warnings: List<ShoppingWarning>,
)
/** API-ROUTE-04/05. Deltas compare with what is left of the current route, both from the same start. */
@Serializable data class RouteUpdateProposal(
    val id: String, val item_change_proposal_id: String, val session_id: String, val input_version: Int, val status: String,
    val proposed_route: RouteView?, val distance_delta_meters: Double?, val duration_delta_seconds: Double?, val expires_at: String,
    val error: RunError?, val warnings: List<ShoppingWarning> = emptyList(),
)
@Serializable data class ItemInput(
    val quantity: String, val offer_ref: OfferRef? = null, val expected_offer_version: String? = null,
    val custom_name: String? = null, val unit: String? = null, val priority: Priority = Priority.RECOMMENDED,
)
