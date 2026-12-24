package com.toked.smartshopping.backend.shopping

import com.toked.smartshopping.backend.*
import com.toked.smartshopping.backend.map.metersTo
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** Only available inside ShoppingData.mutate; callers must not retain this transaction-scoped object. */
class ShoppingWrite internal constructor(c: Connection, owner: UUID, clock: Clock,
    private val customQuantitySteps: Map<String, String>) : ShoppingRead(c, owner, clock) {
    private fun expect(p: PlanRow, expected: Int) {
        if (expected != p.version) throw ApiFailure(409, "VERSION_CONFLICT", details = buildJsonObject { put("current_version", p.version) })
    }
    private fun editable(p: PlanRow) {
        when (p.status) {
            PlanStatus.DRAFT, PlanStatus.BROWSING_PRODUCTS, PlanStatus.BUILDING_LIST, PlanStatus.COMPARING, PlanStatus.OPTIMIZING -> Unit
            PlanStatus.LOADING_PRODUCTS, PlanStatus.FINALIZED, PlanStatus.IN_PROGRESS, PlanStatus.COMPLETED, PlanStatus.CANCELLED, PlanStatus.EXPIRED -> throw ApiFailure(409, "INVALID_STATE")
        }
    }
    private fun audit(id: UUID, action: String, version: Int) {
        execute(c, "INSERT INTO shopping_audit(id,plan_id,owner_id,action,version,occurred_at) VALUES (?,?,?,?,?,?)", UUID.randomUUID(), id, owner, action, version, clock.instant())
    }
    private fun advance(p: PlanRow, status: PlanStatus, action: String) {
        execute(c, "UPDATE shopping_plans SET version=version+1,status=?,current_finalized_revision=NULL,updated_at=? WHERE id=? AND owner_id=?",
            status.name, clock.instant(), p.id, owner)
        execute(c, "UPDATE shopping_revision_validity SET status='INVALIDATED' WHERE plan_id=? AND status='CURRENT'", p.id)
        execute(c, "UPDATE shopping_artifacts SET status='INVALIDATED' WHERE plan_id=? AND input_version<=? AND status NOT IN ('FAILED','COMPLETED','INVALIDATED')", p.id, p.version)
        audit(p.id, action, p.version + 1)
    }
    private fun validateSelections(values: List<Selection>, maxStores: Int): List<Selection> {
        if (values.isEmpty() || values.size > maxStores) invalid("selections", "STORE_LIMIT_EXCEEDED")
        val resolved = values.map { selection ->
            if (selection.retailer_id == null && selection.store_id == null) invalid("selections", "PLACE_REQUIRED")
            val store = selection.store_id?.let(::store)
            if (store != null && selection.retailer_id != null && selection.retailer_id != store.retailer_id) invalid("selections", "INVALID_STORE_RELATION")
            val retailer = selection.retailer_id ?: store?.retailer_id
            retailer?.let { id -> query(c, "SELECT 1 FROM shopping_retailers WHERE id=? AND status='ACTIVE'", id).use { s ->
                s.executeQuery().use { if (!it.next()) invalid("selections", "UNKNOWN_REFERENCE") }
            } }
            Selection(retailer, selection.store_id)
        }
        val stores = resolved.mapNotNull { it.store_id }
        if (resolved.distinct().size != resolved.size || stores.distinct().size != stores.size) invalid("selections", "DUPLICATE_STORE")
        // A retailer-wide selection already includes its branches; avoid ambiguous duplicate context.
        val retailerOnly = resolved.filter { it.store_id == null }.mapNotNull { it.retailer_id }
        if (retailerOnly.any { id -> resolved.count { it.retailer_id == id } > 1 }) invalid("selections", "DUPLICATE_STORE")
        return resolved
    }
    private fun validateCategories(values: List<String>) {
        if (values.isEmpty() || values.distinct().size != values.size) invalid("category_ids", "INVALID_SELECTION")
        values.forEach { id -> query(c, "SELECT 1 FROM shopping_categories WHERE id=? AND status='ACTIVE'", id).use { s ->
            s.executeQuery().use { if (!it.next()) invalid("category_ids", "UNKNOWN_REFERENCE") }
        } }
    }
    fun createDraft(input: DraftInput): PlanView {
        val budget = money.amount(input.budget, input.currency, "budget", positive = true)
        val profile = query(c, "SELECT max_stores,optimization_mode FROM profiles WHERE user_id=?", owner).use { s -> s.executeQuery().use { r ->
            if (r.next()) r.getInt(1) to r.getString(2) else 3 to "BALANCED"
        } }
        val resolved = validateSelections(input.selections, profile.first)
        validateCategories(input.category_ids)
        val id = UUID.randomUUID()
        val now = clock.instant()
        execute(c, "INSERT INTO shopping_plans(id,owner_id,currency,budget,max_stores,selected_mode,created_at,updated_at) VALUES (?,?,?,?,?,?,?,?)",
            id, owner, input.currency, budget, profile.first, profile.second, now, now)
        resolved.forEachIndexed { index, selection -> execute(c, "INSERT INTO shopping_plan_selections(plan_id,position,retailer_id,store_id) VALUES (?,?,?,?)", id, index, selection.retailer_id, selection.store_id) }
        input.category_ids.forEach { execute(c, "INSERT INTO shopping_plan_categories(plan_id,category_id) VALUES (?,?)", id, it) }
        audit(id, "DRAFT_CREATED", 1)
        return plan(id)
    }
    /** All edited inputs, invalidation and the one version advance commit atomically. */
    fun updatePlan(id: UUID, expected: Int, budget: String?, newSelections: List<Selection>?, categoryIds: List<String>?): PlanView {
        val p = row(id); expect(p, expected); editable(p)
        val nextBudget = budget?.let { money.amount(it, p.currency, "budget", positive = true) } ?: p.budget.toBigDecimal()
        val oldSelections = selections(id)
        val oldCategories = categories(id)
        val nextSelections = newSelections?.let { validateSelections(it, p.maxStores) } ?: oldSelections
        categoryIds?.let(::validateCategories)
        val nextCategories = categoryIds?.sorted() ?: oldCategories
        val contextChanged = nextSelections != oldSelections || nextCategories != oldCategories
        if (!contextChanged && nextBudget.compareTo(p.budget.toBigDecimal()) == 0) return plan(id)
        execute(c, "UPDATE shopping_plans SET budget=? WHERE id=?", nextBudget, id)
        if (contextChanged) {
            execute(c, "DELETE FROM shopping_plan_selections WHERE plan_id=?", id)
            nextSelections.forEachIndexed { index, selection -> execute(c,
                "INSERT INTO shopping_plan_selections(plan_id,position,retailer_id,store_id) VALUES (?,?,?,?)",
                id, index, selection.retailer_id, selection.store_id) }
            execute(c, "DELETE FROM shopping_plan_categories WHERE plan_id=?", id)
            nextCategories.forEach { execute(c, "INSERT INTO shopping_plan_categories(plan_id,category_id) VALUES (?,?)", id, it) }
            execute(c, "UPDATE shopping_plans SET catalog_status='FAILED' WHERE id=?", id)
        }
        val hasItems = records(id, p.currency).isNotEmpty()
        val nextStatus = if (contextChanged) { if (hasItems) PlanStatus.BUILDING_LIST else PlanStatus.DRAFT } else p.status
        advance(p, nextStatus, "PLAN_INPUTS_CHANGED")
        val result = plan(id)
        return if (contextChanged) result.copy(warnings = result.warnings + ShoppingWarning("PLAN_CONTEXT_CHANGED",
            "Nơi mua hoặc nhóm hàng đã đổi. Cần tải lại catalog và kiểm tra các món đã chọn.", result.items.map { it.id })) else result
    }
    /** A Plan with a revision is only hidden (V15): its snapshots, Session and History stay. Others are removed; audit rows are kept (V11). */
    fun deletePlan(id: UUID, expected: Int) {
        val p = row(id); expect(p, expected)
        if (p.status == PlanStatus.IN_PROGRESS) throw ApiFailure(409, "INVALID_STATE")
        if (p.revision > 0) {
            execute(c, "UPDATE shopping_plans SET deleted_at=?,version=version+1 WHERE id=? AND owner_id=?", clock.instant(), id, owner)
            execute(c, "DELETE FROM catalog_refresh_jobs WHERE plan_id=?", id)
            audit(id, "PLAN_DELETED", p.version + 1)
            return
        }
        for (table in listOf("shopping_template_runs", "shopping_runs", "shopping_artifacts", "shopping_items", "shopping_plan_categories", "shopping_plan_selections"))
            execute(c, "DELETE FROM $table WHERE plan_id=?", id)
        execute(c, "DELETE FROM shopping_plans WHERE id=? AND owner_id=?", id, owner)
        audit(id, "PLAN_DELETED", p.version + 1)
    }
    /** Catalog adapters will call this after their I/O has finished, never from inside a provider transaction. */
    fun queueCatalogRefresh(id: UUID, expected: Int): PlanView {
        val current = row(id); expect(current, expected)
        if (current.catalog == CatalogStatus.LOADING) throw ApiFailure(409, "CATALOG_REFRESH_IN_PROGRESS")
        val view = catalogState(id, expected, CatalogStatus.LOADING)
        execute(c, "INSERT INTO catalog_refresh_jobs(plan_id,version,owner_id,status) VALUES (?,?,?,'QUEUED')", id, view.plan.version, owner)
        return view
    }
    fun catalogState(id: UUID, expected: Int, state: CatalogStatus): PlanView {
        val p = row(id); expect(p, expected)
        if (p.status !in setOf(PlanStatus.DRAFT, PlanStatus.LOADING_PRODUCTS, PlanStatus.BROWSING_PRODUCTS, PlanStatus.BUILDING_LIST, PlanStatus.COMPARING, PlanStatus.OPTIMIZING)) throw ApiFailure(409, "INVALID_STATE")
        if (p.catalog == state) return plan(id)
        if (state != CatalogStatus.LOADING && p.catalog != CatalogStatus.LOADING) throw ApiFailure(409, "INVALID_STATE")
        val hasItems = records(id, p.currency).isNotEmpty()
        val status = when (state) {
            CatalogStatus.LOADING -> if (hasItems) PlanStatus.BUILDING_LIST else PlanStatus.LOADING_PRODUCTS
            CatalogStatus.READY, CatalogStatus.PARTIAL, CatalogStatus.EMPTY -> if (hasItems) PlanStatus.BUILDING_LIST else PlanStatus.BROWSING_PRODUCTS
            CatalogStatus.FAILED -> if (hasItems) PlanStatus.BUILDING_LIST else PlanStatus.DRAFT
        }
        advance(p, status, "CATALOG_STATE_CHANGED")
        execute(c, "UPDATE shopping_plans SET catalog_status=? WHERE id=?", state.name, id)
        return plan(id)
    }
    fun changeBudget(id: UUID, expected: Int, budget: String): PlanView {
        val p = row(id); expect(p, expected); editable(p)
        val value = money.amount(budget, p.currency, "budget", positive = true)
        if (value.compareTo(p.budget.toBigDecimal()) == 0) return plan(id)
        execute(c, "UPDATE shopping_plans SET budget=? WHERE id=?", value, id)
        advance(p, p.status, "BUDGET_CHANGED")
        return plan(id)
    }
    /** The offer as the User saw it: same price version, in stock, inside the Plan's places and categories, with price metadata. */
    private fun chosenOffer(p: PlanRow, ref: OfferRef, expectedVersion: String?): SelectedOffer {
        val id = p.id
        val selected = selected(ref); val offer = selected.offer
        if (offer.version != expectedVersion) throw ApiFailure(409, "PRICE_CHANGED")
        if (offer.stock_status == StockStatus.OUT_OF_STOCK) throw ApiFailure(409, "OFFER_UNAVAILABLE")
        if (offer.currency != p.currency) invalid("currency", "CURRENCY_MISMATCH")
        // A branch also accepts its chain's retailer-scoped offers; the catalog lists them with RETAILER_PRICE_NOT_STORE_CONFIRMED.
        val inContext = selections(id).any { it.covers(offer) }
        val planCategories = categories(id)
        // Same rule as the catalog page: a CATALOG offer is in context when any of its entry categories overlaps the Plan,
        // not only the product's first (primary) category.
        val inCategory = selected.category in planCategories || (offer.ref.kind == OfferKind.CATALOG &&
            query(c, "SELECT 1 FROM catalog_entries WHERE offer_id=? AND category_ids && ?::text[]", offer.ref.id, c.createArrayOf("text", planCategories.toTypedArray()))
                .use { s -> s.executeQuery().use { it.next() } })
        if (!inContext || !inCategory) invalid("offer_ref", "OUTSIDE_PLAN_CONTEXT")
        if (offer.price != null) {
            money.amount(offer.price, p.currency)
            if (offer.source.isNullOrBlank() || offer.observed_at == null || offer.freshness == Freshness.UNKNOWN) throw ApiFailure(422, "OFFER_METADATA_INCOMPLETE")
            val observed = try { Instant.parse(offer.observed_at) } catch (_: java.time.format.DateTimeParseException) { throw ApiFailure(422, "OFFER_METADATA_INCOMPLETE") }
            if (observed > clock.instant()) throw ApiFailure(422, "OFFER_METADATA_INCOMPLETE")
        }
        return selected
    }
    fun addItem(id: UUID, expected: Int, input: ItemInput): PlanView {
        val p = row(id); expect(p, expected); editable(p)
        if (p.status == PlanStatus.DRAFT) throw ApiFailure(409, "INVALID_STATE")
        if ((input.offer_ref == null) == input.custom_name.isNullOrBlank()) invalid("offer_ref", "CHOOSE_OFFER_OR_CUSTOM_NAME")
        val selected = input.offer_ref?.let { chosenOffer(p, it, input.expected_offer_version) }
        val offer = selected?.offer
        val unit = selected?.unit ?: input.unit?.trim()?.takeIf { it.isNotEmpty() } ?: invalid("unit", "REQUIRED")
        if (selected != null && input.unit != null && input.unit != unit) invalid("unit", "UNIT_MISMATCH")
        val step = selected?.step ?: customQuantitySteps[unit] ?: "1"
        val quantity = money.quantity(input.quantity, step)
        val productId = selected?.product?.id
        val customName = if (productId == null) selected?.customName ?: input.custom_name!!.trim() else null
        val duplicate = query(c, "SELECT id FROM shopping_items WHERE plan_id=? AND ((?::text IS NOT NULL AND product_id=?) OR (?::text IS NULL AND lower(custom_name)=lower(?) AND unit=?))",
            id, productId, productId, productId, customName, unit).use { s -> s.executeQuery().use { r -> if (r.next()) r.uuid("id") else null } }
        if (duplicate != null) throw ApiFailure(409, "DUPLICATE_ITEM", details = buildJsonObject { put("item_id", duplicate.toString()) })
        execute(c, """INSERT INTO shopping_items(id,plan_id,product_id,custom_name,offer_kind,offer_id,quantity,quantity_step,unit,priority,
            product_snapshot,store_snapshot,selected_price_snapshot) VALUES (?,?,?,?,?,?,?,?,?,?,?::jsonb,?::jsonb,?::jsonb)""",
            UUID.randomUUID(), id, productId, customName, offer?.ref?.kind?.name, offer?.ref?.id, quantity, step.toBigDecimal(), unit, input.priority.name,
            selected?.product?.let { shoppingJson.encodeToString(it) }, selected?.store?.let { shoppingJson.encodeToString(it) }, offer?.let { shoppingJson.encodeToString(it) })
        advance(p, PlanStatus.BUILDING_LIST, "ITEM_ADDED")
        return plan(id)
    }
    fun changeItem(id: UUID, itemId: UUID, expected: Int, quantity: String? = null, priority: Priority? = null): PlanView {
        val p = row(id); expect(p, expected); editable(p)
        val record = records(id, p.currency).find { it.item.id == itemId.toString() } ?: throw ApiFailure(404, "RESOURCE_NOT_FOUND")
        val nextQuantity = money.quantity(quantity ?: record.item.quantity, record.step)
        val nextPriority = priority ?: record.item.priority
        if (nextQuantity.compareTo(record.item.quantity.toBigDecimal()) == 0 && nextPriority == record.item.priority) return plan(id)
        execute(c, "UPDATE shopping_items SET quantity=?,priority=? WHERE plan_id=? AND id=?", nextQuantity, nextPriority.name, id, itemId)
        advance(p, PlanStatus.BUILDING_LIST, "ITEM_CHANGED")
        return plan(id)
    }
    fun removeItem(id: UUID, itemId: UUID, expected: Int, confirmEssential: Boolean = false): PlanView {
        val p = row(id); expect(p, expected); editable(p)
        val item = records(id, p.currency).find { it.item.id == itemId.toString() }?.item ?: throw ApiFailure(404, "RESOURCE_NOT_FOUND")
        if (item.priority == Priority.ESSENTIAL && !confirmEssential) throw ApiFailure(409, "ESSENTIAL_CONFIRMATION_REQUIRED")
        execute(c, "DELETE FROM shopping_items WHERE plan_id=? AND id=?", id, itemId)
        advance(p, PlanStatus.BUILDING_LIST, "ITEM_REMOVED")
        return plan(id)
    }
    /** Persistence primitive after a future Finalize service has validated review/price/consent in this transaction. */
    fun appendRevision(id: UUID, expected: Int): RevisionSnapshot {
        val p = row(id); expect(p, expected)
        if (p.status !in setOf(PlanStatus.BUILDING_LIST, PlanStatus.COMPARING, PlanStatus.OPTIMIZING)) throw ApiFailure(409, "INVALID_STATE")
        val records = records(id, p.currency)
        if (records.isEmpty()) throw ApiFailure(422, "EMPTY_LIST")
        val now = clock.instant()
        val view = plan(id)
        val finalized = view.plan.copy(version = p.version + 1, revision = p.revision + 1, status = PlanStatus.FINALIZED, updated_at = now.toString())
        val stores = (records.mapNotNull { it.store } + selections(id).mapNotNull { it.store_id?.let(::store) }).distinctBy { it.id }
        val snapshot = RevisionSnapshot(finalized, records.map { it.item }, records.mapNotNull { it.product }.distinctBy { it.id }, stores,
            records.map { r -> Allocation(r.item.id, r.item.offer_ref, r.store?.id, r.item.selected_price_snapshot?.retailer_id,
                r.item.quantity, r.item.selected_price_snapshot, r.item.subtotal) }, now.toString())
        execute(c, "INSERT INTO shopping_plan_revisions(plan_id,revision,finalized_at,payload) VALUES (?,?,?,?::jsonb)", id, finalized.revision, now, shoppingJson.encodeToString(snapshot))
        advance(p, PlanStatus.BUILDING_LIST, "REVISION_APPENDED")
        execute(c, "UPDATE shopping_plans SET revision=?,current_finalized_revision=?,status='FINALIZED' WHERE id=?", finalized.revision, finalized.revision, id)
        execute(c, "INSERT INTO shopping_revision_validity(plan_id,revision,status) VALUES (?,?,'CURRENT')", id, finalized.revision)
        return snapshot
    }
    private fun saveRefreshed(id: UUID, state: ReviewState) = state.refreshed.forEach { (itemId, offer) ->
        execute(c, "UPDATE shopping_items SET selected_price_snapshot=?::jsonb WHERE plan_id=? AND id=?", shoppingJson.encodeToString(offer), id, UUID.fromString(itemId))
    }
    private fun saveRun(p: PlanRow, kind: String, reviewId: String?, payload: JsonElement): PlanRun {
        val runId = registerArtifact(p.id, p.version, kind, "SUCCEEDED")
        execute(c, "INSERT INTO shopping_runs(id,plan_id,owner_id,review_id,payload,created_at) VALUES (?,?,?,?,?::jsonb,?)",
            runId, p.id, owner, reviewId, payload.toString(), clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS))
        return planRun(p.id, runId, kind)
    }
    /** A run that no longer describes the Plan can be read but not accepted. */
    private fun liveRun(p: PlanRow, runId: UUID, kind: String): JsonObject = planRun(p.id, runId, kind).let { run ->
        run.result.takeIf { run.input_version == p.version && clock.instant().isBefore(Instant.parse(run.expires_at)) } ?: throw ApiFailure(409, "RESULT_STALE")
    }
    /** API-OPT-01. Saves a proposal only; the list does not change. */
    fun createOptimization(id: UUID, expected: Int, mode: String, travel: Map<Set<String>, com.toked.smartshopping.backend.map.Leg>): PlanRun {
        val p = row(id); expect(p, expected)
        val (reviewId, result) = optimization(id, mode, travel)
        return saveRun(p, "OPTIMIZATION", reviewId, shoppingJson.encodeToJsonElement(result))
    }
    /** API-OPT-03: only the actions the User chose, all or nothing. */
    fun acceptOptimization(id: UUID, runId: UUID, expected: Int, optionId: String, actionIds: List<String>, confirmedEssential: List<String>): PlanView {
        val p = row(id)
        val result = shoppingJson.decodeFromJsonElement<OptimizationResult>(liveRun(p, runId, "OPTIMIZATION"))
        expect(p, expected); editable(p)
        val option = result.options.find { it.id == optionId } ?: invalid("option_id", "UNKNOWN_REFERENCE")
        if (actionIds.isEmpty() || actionIds.distinct().size != actionIds.size) invalid("action_ids", "INVALID_SELECTION")
        val actions = actionIds.map { actionId -> option.actions.find { it.id == actionId } ?: invalid("action_ids", "UNKNOWN_REFERENCE") }
        val unconfirmed = actions.filter { it.requires_essential_confirmation && it.id !in confirmedEssential }
        if (unconfirmed.isNotEmpty()) throw ApiFailure(409, "ESSENTIAL_CONFIRMATION_REQUIRED", details = buildJsonObject { putJsonArray("action_ids") { unconfirmed.forEach { add(it.id) } } })
        val state = reviewState(id, clock.instant())
        val stored = query(c, "SELECT review_id FROM shopping_runs WHERE id=?", runId).use { s -> s.executeQuery().use { r -> r.next(); r.getString(1) } }
        if (state.review.review_id != stored) throw ApiFailure(409, "RESULT_STALE")
        // The totals shown with the option used these prices.
        saveRefreshed(id, state)
        actions.forEach { action ->
            val itemId = UUID.fromString(action.item_id)
            when (action.kind) {
                ActionKind.REMOVE_ITEM -> execute(c, "DELETE FROM shopping_items WHERE plan_id=? AND id=?", id, itemId)
                ActionKind.REDUCE_QUANTITY -> execute(c, "UPDATE shopping_items SET quantity=? WHERE plan_id=? AND id=?", action.quantity!!.toBigDecimal(), id, itemId)
                ActionKind.REPLACE_OFFER, ActionKind.REALLOCATE_STORE -> replaceOffer(p, itemId, action.offer_ref!!, option.allocations.first { it.item_id == action.item_id }.price_snapshot!!.version)
            }
        }
        advance(p, PlanStatus.BUILDING_LIST, "OPTIMIZATION_ACCEPTED")
        return plan(id)
    }
    /** API-SUGGEST-01. Items need a loaded catalog, so a Draft has nothing to suggest yet. */
    fun createSuggestions(id: UUID, expected: Int): PlanRun {
        val p = row(id); expect(p, expected); editable(p)
        if (p.status == PlanStatus.DRAFT) throw ApiFailure(409, "INVALID_STATE")
        val result = suggestions(id)
        if (result.suggestions.isEmpty()) throw ApiFailure(422, "NO_VALID_OPTIONS")
        return saveRun(p, "SUGGESTION", null, shoppingJson.encodeToJsonElement(result))
    }
    /** API-SUGGEST-03: only what the User ticked, all or nothing. */
    fun acceptSuggestions(id: UUID, runId: UUID, expected: Int, chosen: List<String>): PlanView {
        val p = row(id); val result = shoppingJson.decodeFromJsonElement<SuggestionResult>(liveRun(p, runId, "SUGGESTION")); expect(p, expected)
        if (chosen.isEmpty() || chosen.distinct().size != chosen.size) invalid("suggestion_ids", "INVALID_SELECTION")
        val picked = chosen.map { key -> result.suggestions.find { it.id == key } ?: invalid("suggestion_ids", "UNKNOWN_REFERENCE") }
        return picked.fold(plan(id)) { view, s ->
            try { addItem(id, view.plan.version, ItemInput(s.quantity, s.offer_ref, s.expected_offer_version, priority = s.priority)) }
            catch (failure: ApiFailure) { throw if (failure.code in setOf("PRICE_CHANGED", "OFFER_UNAVAILABLE", "RESOURCE_NOT_FOUND")) ApiFailure(409, "RESULT_STALE") else failure }
        }
    }
    private fun replaceOffer(p: PlanRow, itemId: UUID, ref: OfferRef, version: String) {
        val chosen = try { chosenOffer(p, ref, version) } catch (_: ApiFailure) { throw ApiFailure(409, "RESULT_STALE") }
        if (!chosen.offer.comparable) throw ApiFailure(409, "RESULT_STALE")
        execute(c, """UPDATE shopping_items SET product_id=?,custom_name=?,offer_kind=?,offer_id=?,quantity_step=?,unit=?,product_snapshot=?::jsonb,store_snapshot=?::jsonb,
            selected_price_snapshot=?::jsonb WHERE plan_id=? AND id=?""", chosen.product?.id, chosen.customName.takeIf { chosen.product == null }, ref.kind.name, ref.id, chosen.step.toBigDecimal(), chosen.unit,
            chosen.product?.let { shoppingJson.encodeToString(it) }, chosen.store?.let { shoppingJson.encodeToString(it) }, shoppingJson.encodeToString(chosen.offer), p.id, itemId)
    }
    /** API-FINAL-02 for a direct List review (no optimization option). Totals come from the server, never the client. */
    fun finalize(id: UUID, expected: Int, reviewId: String, confirmPriceChanges: Boolean): FinalizedPlan {
        val p = row(id); expect(p, expected)
        val state = reviewState(id, clock.instant())
        if (state.review.review_id != reviewId) throw ApiFailure(409, "PRICE_CHANGED")
        if (!state.review.can_finalize) throw ApiFailure(422, "STORE_LIMIT_EXCEEDED")
        if (state.review.price_changed_item_ids.isNotEmpty() && !confirmPriceChanges) throw ApiFailure(409, "PRICE_CONFIRMATION_REQUIRED")
        saveRefreshed(id, state)
        val snapshot = appendRevision(id, expected)
        val view = plan(id)
        return FinalizedPlan(view.plan, snapshot.plan.revision, snapshot.finalized_at, snapshot.allocations,
            snapshot.allocations.mapNotNull { it.price_snapshot }, view.plan.budget_summary, state.review.view.warnings)
    }
    fun reopen(id: UUID, expected: Int): PlanView {
        val p = row(id); expect(p, expected)
        if (p.status != PlanStatus.FINALIZED) throw ApiFailure(409, "INVALID_STATE")
        advance(p, PlanStatus.BUILDING_LIST, "PLAN_REOPENED")
        return plan(id)
    }
    /** Session start/complete keep the finalized revision CURRENT, so they move status/version without advance(). */
    private fun planStatus(p: PlanRow, status: PlanStatus, action: String) {
        execute(c, "UPDATE shopping_plans SET version=version+1,status=?,updated_at=? WHERE id=? AND owner_id=?", status.name, clock.instant(), p.id, owner)
        audit(p.id, action, p.version + 1)
    }
    /** API-SESSION-01. Items are copied from the finalized revision, never from the live catalog. */
    fun startSession(id: UUID, expected: Int, revision: Int, routeId: String?): SessionView {
        val p = row(id)
        query(c, "SELECT id FROM shopping_sessions WHERE plan_id=? AND owner_id=? AND status='IN_PROGRESS'", id, owner).use { s -> s.executeQuery().use { r ->
            if (r.next()) throw ApiFailure(409, "INVALID_STATE", details = buildJsonObject { put("session_id", r.uuid("id").toString()) })
        } }
        expect(p, expected)
        if (p.status != PlanStatus.FINALIZED || p.current != revision) throw ApiFailure(409, "INVALID_STATE")
        // Only a READY route of this revision and Plan version may become ACTIVE; a reopened Plan has already invalidated it.
        val route = routeId?.let { routeRun(id, parseId(it)) }
        if (route != null && (route.result?.status != "READY" || route.result.plan_revision != revision || route.input_version != p.version))
            throw ApiFailure(409, "INVALID_STATE", details = buildJsonObject { put("route_status", route.result?.status ?: route.status) })
        val snapshot = revision(id, revision)
        val sessionId = UUID.randomUUID()
        val items = snapshot.items.map { item ->
            val offer = item.selected_price_snapshot
            val product = offer?.product ?: snapshot.products.find { it.id == item.product_id }
            SessionItemSnapshot(UUID.randomUUID().toString(), item.id, item.product_id, product, item.custom_name, product?.category_id, item.offer_ref,
                offer?.retailer_id, offer?.store_id, snapshot.stores.find { it.id == offer?.store_id }, item.quantity, item.unit, item.priority, offer,
                ItemOutcome.PENDING, ItemOrigin.INITIAL_PLAN)
        }
        execute(c, "INSERT INTO shopping_sessions(id,plan_id,plan_revision,owner_id,version,status,currency,budget,initial_items,route_id) VALUES (?,?,?,?,1,'IN_PROGRESS',?,?,?::jsonb,?)",
            sessionId, id, revision, owner, p.currency, p.budget.toBigDecimal(), shoppingJson.encodeToString(items), route?.let { UUID.fromString(it.id) })
        route?.let { execute(c, "UPDATE shopping_artifacts SET status='ACTIVE' WHERE id=?", UUID.fromString(it.id)) }
        items.forEach { execute(c, "INSERT INTO shopping_session_items(id,session_id,snapshot,status,origin) VALUES (?,?,?::jsonb,'PENDING','INITIAL_PLAN')",
            UUID.fromString(it.id), sessionId, shoppingJson.encodeToString(it)) }
        planStatus(p, PlanStatus.IN_PROGRESS, "SESSION_STARTED")
        return session(sessionId)
    }
    private fun openSession(id: UUID, expected: Int): SessionRow = openVersion(sessionRow(id, lock = true), expected)
    /** API-SESSION-03: tick, remove and their undo. One side of every transition is PENDING; no price is asked or accepted. */
    fun itemOutcome(sessionId: UUID, itemId: UUID, expected: Int, status: ItemOutcome): SessionView {
        openSession(sessionId, expected)
        val current = query(c, "SELECT status FROM shopping_session_items WHERE session_id=? AND id=?", sessionId, itemId).use { s -> s.executeQuery().use { r ->
            if (!r.next()) throw ApiFailure(404, "RESOURCE_NOT_FOUND")
            ItemOutcome.valueOf(r.getString(1))
        } }
        if (current == status) return session(sessionId)
        val userOutcomes = setOf(ItemOutcome.PENDING, ItemOutcome.PURCHASED, ItemOutcome.REMOVED_BY_USER)
        if (current !in userOutcomes || status !in userOutcomes || (current != ItemOutcome.PENDING && status != ItemOutcome.PENDING)) throw ApiFailure(409, "INVALID_STATE")
        execute(c, "UPDATE shopping_session_items SET status=? WHERE session_id=? AND id=?", status.name, sessionId, itemId)
        execute(c, "UPDATE shopping_sessions SET version=version+1 WHERE id=?", sessionId)
        return session(sessionId)
    }
    private fun changedItem(proposal: ItemChangeProposal, chosen: SelectedOffer) = SessionItemSnapshot(UUID.randomUUID().toString(), null, chosen.product?.id,
        chosen.product, chosen.customName, chosen.category, proposal.offer_ref, chosen.offer.retailer_id, chosen.offer.store_id, chosen.store, proposal.quantity,
        chosen.unit, proposal.priority, chosen.offer, ItemOutcome.PENDING,
        if (proposal.kind == ChangeKind.ADD) ItemOrigin.ADDED_DURING_SHOPPING else ItemOrigin.REPLACEMENT, proposal.item_id)
    /**
     * API-SESSION-04. Nothing in the Session changes and its version stays; a new proposal replaces the previous one.
     * Offers must be in the Plan's places, so a change can never need a fourth store (BR-54C).
     */
    fun createItemProposal(sessionId: UUID, expected: Int, kind: ChangeKind, itemId: UUID?, input: ItemInput, priority: Priority?): ItemChangeProposal {
        // Plan before Session: the same lock order as startSession.
        val p = row(sessionRow(sessionId).planId); val s = openSession(sessionId, expected)
        if ((kind == ChangeKind.REPLACE) != (itemId != null)) invalid("item_id", if (itemId == null) "REQUIRED" else "NOT_ALLOWED")
        val items = sessionItems(sessionId)
        val old = itemId?.let { id -> items.find { it.id == id.toString() } ?: throw ApiFailure(404, "RESOURCE_NOT_FOUND") }
        if (old != null && old.status != ItemOutcome.PENDING) throw ApiFailure(409, "INVALID_STATE")
        val chosen = chosenOffer(p, input.offer_ref ?: invalid("offer_ref", "REQUIRED"), input.expected_offer_version)
        val route = sessionRoute(sessionId)
        val draft = ItemChangeProposal(UUID.randomUUID().toString(), sessionId.toString(), s.version, kind, old?.id, input.offer_ref, chosen.offer.version,
            chosen.offer.retailer_id, chosen.offer.store_id, money.quantity(input.quantity, chosen.step).stripTrailingZeros().toPlainString(),
            priority ?: old?.priority ?: Priority.RECOMMENDED,
            route != null && route.stops.none { it.place == (chosen.offer.retailer_id ?: chosen.offer.store_id) },
            clock.instant().plusSeconds(600).toString(), emptyList())
        val after = items.filter { it.id != old?.id } + changedItem(draft, chosen)
        val proposal = draft.copy(warnings = money.sessionSummary(s.budget, s.currency, after).warnings.filter { it.code == "OVER_BUDGET" })
        execute(c, "DELETE FROM shopping_item_proposals WHERE session_id=?", sessionId)
        execute(c, "INSERT INTO shopping_item_proposals(id,session_id,payload) VALUES (?,?,?::jsonb)", UUID.fromString(proposal.id), sessionId, shoppingJson.encodeToString(proposal))
        return proposal
    }
    /** API-SESSION-07: the items, active route and Session version stay as they were. */
    fun rejectItemProposal(sessionId: UUID, proposalId: UUID, expected: Int) {
        openSession(sessionId, expected); itemProposal(sessionId, proposalId)
        execute(c, "DELETE FROM shopping_item_proposals WHERE id=?", proposalId)
    }
    /** API-ROUTE-04 commit, after the map I/O. Only the proposal row changes; the active route is untouched. */
    internal fun saveRouteProposal(sessionId: UUID, expected: Int, proposalId: UUID, start: Coordinate, added: String,
        planned: com.toked.smartshopping.backend.map.PlannedRoute?, before: com.toked.smartshopping.backend.map.RouteLine?, failure: String?): RouteUpdateProposal {
        val s = openSession(sessionId, expected)
        val proposal = liveProposal(sessionId, proposalId, s.version)
        val current = sessionRoute(sessionId) ?: throw ApiFailure(409, "INVALID_STATE")
        val id = UUID.randomUUID()
        val route = planned?.let { routeView(id, s.planId, s.revision, start, current.travel_mode, it.copy(missingRetailerIds = current.missing_retailer_ids - added),
            current.warnings.firstOrNull { w -> w.code == "STORE_SKIPPED" }?.affected_ids.orEmpty() - added, clock.instant()) }
        val result = RouteUpdateProposal(id.toString(), proposal.id, sessionId.toString(), s.version, if (route == null) "FAILED" else "READY", route,
            route?.let { it.distance_meters - (before?.distanceMeters ?: 0.0) }, route?.let { it.duration_seconds - (before?.durationSeconds ?: 0.0) },
            proposal.expires_at, failure?.let(::routeError), route?.warnings.orEmpty())
        execute(c, "UPDATE shopping_item_proposals SET route_proposal=?::jsonb WHERE id=?", shoppingJson.encodeToString(result), proposalId)
        return result
    }
    /** API-SESSION-06: new item, old item REPLACED, route switch and one version step commit together or not at all. */
    fun confirmItemProposal(sessionId: UUID, proposalId: UUID, expected: Int, routeProposalId: UUID?, acceptRoute: Boolean): SessionView {
        val p = row(sessionRow(sessionId).planId); val s = openSession(sessionId, expected)
        val proposal = liveProposal(sessionId, proposalId, s.version)
        val chosen = chosenOffer(p, proposal.offer_ref, proposal.expected_offer_version)
        if (proposal.route_recalculation_required) {
            val route = routeProposalId?.takeIf { acceptRoute }?.let { routeProposal(sessionId, it) }?.proposed_route ?: throw ApiFailure(409, "ROUTE_CONFIRMATION_REQUIRED")
            val routeId = UUID.fromString(route.id)
            execute(c, "UPDATE shopping_artifacts SET status='INVALIDATED' WHERE id=(SELECT route_id FROM shopping_sessions WHERE id=?)", sessionId)
            insertRoute(routeId, p, s.revision, "ACTIVE", route, null, route.missing_retailer_ids, Instant.parse(route.created_at))
            execute(c, "UPDATE shopping_sessions SET route_id=? WHERE id=?", routeId, sessionId)
        }
        val item = changedItem(proposal, chosen)
        val replaced = proposal.item_id?.let(UUID::fromString)
        replaced?.let { execute(c, "UPDATE shopping_session_items SET status='REPLACED' WHERE session_id=? AND id=?", sessionId, it) }
        execute(c, "INSERT INTO shopping_session_items(id,session_id,snapshot,status,origin,replaces_session_item_id) VALUES (?,?,?::jsonb,'PENDING',?,?)",
            UUID.fromString(item.id), sessionId, shoppingJson.encodeToString(item), item.origin.name, replaced)
        execute(c, "DELETE FROM shopping_item_proposals WHERE id=?", proposalId)
        execute(c, "UPDATE shopping_sessions SET version=version+1 WHERE id=?", sessionId)
        return session(sessionId)
    }
    /** API-SESSION-09. COMPLETED and the single History row commit together (V5 deferred trigger + UNIQUE session_id). */
    fun completeSession(sessionId: UUID, expected: Int, confirmedSkips: List<String>): CompletionResult {
        // Plan before Session: the same lock order as startSession.
        val p = row(sessionRow(sessionId).planId)
        val s = openSession(sessionId, expected)
        val pending = sessionItems(sessionId).filter { it.status == ItemOutcome.PENDING }.map { it.id }
        if (pending.toSet() != confirmedSkips.toSet()) throw ApiFailure(409, "PENDING_ITEMS_REQUIRE_CONFIRMATION",
            details = buildJsonObject { put("pending_item_ids", JsonArray(pending.map(::JsonPrimitive))) })
        execute(c, "UPDATE shopping_session_items SET status='SKIPPED_AT_COMPLETION' WHERE session_id=? AND status='PENDING'", sessionId)
        val items = sessionItems(sessionId)
        val total = money.sessionSummary(s.budget, s.currency, items, purchasedOnly = true)
        val history = HistorySnapshot(UUID.randomUUID().toString(), sessionId.toString(), p.id.toString(), s.revision,
            shoppingJson.decodeFromString(s.initialItems), items, total.selected_total, total.is_complete, total.missing_price_item_ids, s.currency,
            clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS).toString(), total.warnings)
        execute(c, "INSERT INTO shopping_history(id,session_id,owner_id,payload) VALUES (?,?,?,?::jsonb)", UUID.fromString(history.id), sessionId, owner, shoppingJson.encodeToString(history))
        execute(c, "UPDATE shopping_sessions SET version=version+1,status='COMPLETED' WHERE id=?", sessionId)
        execute(c, "UPDATE shopping_artifacts SET status='COMPLETED' WHERE id=(SELECT route_id FROM shopping_sessions WHERE id=?)", sessionId)
        planStatus(p, PlanStatus.COMPLETED, "SESSION_COMPLETED")
        return CompletionResult(session(sessionId), history)
    }
    /** API-TEMPLATE-01: needs only. A History source copies PURCHASED items; no price or offer is carried over. */
    fun createTemplate(name: String, planId: UUID?, historyId: UUID?): Template {
        val title = name.trim()
        if (title.isEmpty()) invalid("name", "REQUIRED")
        if (title.length > 120) invalid("name", "TOO_LONG")
        if ((planId == null) == (historyId == null)) invalid("source_plan_id", "CHOOSE_ONE_SOURCE")
        val items = if (planId != null) records(planId, row(planId).currency).map { r ->
            TemplateItem(UUID.randomUUID().toString(), r.item.product_id, r.item.custom_name, r.product?.name ?: r.item.custom_name ?: r.item.unit, r.item.quantity, r.item.unit, r.item.priority)
        } else history(historyId!!).final_items.filter { it.status == ItemOutcome.PURCHASED }.map {
            TemplateItem(UUID.randomUUID().toString(), it.product_id, it.custom_name, it.product_snapshot?.name ?: it.custom_name ?: it.unit, it.quantity, it.unit, it.priority)
        }
        if (items.isEmpty()) throw ApiFailure(422, "EMPTY_LIST")
        val id = UUID.randomUUID()
        execute(c, "INSERT INTO shopping_templates(id,owner_id,name,source_plan_id,source_history_id,items,created_at) VALUES (?,?,?,?,?,?::jsonb,?)",
            id, owner, title, planId, historyId, shoppingJson.encodeToString(items), clock.instant())
        return template(id)
    }
    /** API-TEMPLATE-04: removes only the template; its source Plan/History is untouched. */
    fun deleteTemplate(id: UUID, expected: Int) {
        val current = template(id).version
        if (current != expected) throw ApiFailure(409, "VERSION_CONFLICT", details = buildJsonObject { put("current_version", current) })
        execute(c, "DELETE FROM shopping_templates WHERE id=? AND owner_id=?", id, owner)
    }
    /** API-TEMPLATE-05: the Draft and its catalog job commit before any provider I/O; the template itself is not changed. */
    fun reuseTemplate(templateId: UUID, expectedTemplateVersion: Int, input: DraftInput): TemplateReuseRun {
        val template = template(templateId)
        if (template.version != expectedTemplateVersion) throw ApiFailure(409, "VERSION_CONFLICT", details = buildJsonObject { put("current_version", template.version) })
        val draft = createDraft(input)
        val planId = UUID.fromString(draft.plan.id)
        val queued = queueCatalogRefresh(planId, draft.plan.version)
        val runId = UUID.randomUUID()
        execute(c, "INSERT INTO shopping_template_runs(id,owner_id,plan_id,template_id,input_version,items,created_at) VALUES (?,?,?,?,?,?::jsonb,?)",
            runId, owner, planId, templateId, queued.plan.version, shoppingJson.encodeToString(template.items), clock.instant())
        return templateRun(planId, runId)
    }
    /** API-TEMPLATE-07: only the matches the User confirmed, each re-validated by addItem (price version, stock, context, step). */
    fun acceptTemplateMatches(planId: UUID, expected: Int, runId: UUID, matches: List<Pair<String, ItemInput>>): PlanView {
        val run = templateRun(planId, runId)
        if (run.status != "SUCCEEDED") throw ApiFailure(409, "INVALID_STATE")
        if (matches.isEmpty()) invalid("matches", "REQUIRED")
        if (matches.map { it.first }.distinct().size != matches.size) invalid("matches", "DUPLICATE_ITEM")
        var version = expected
        for ((itemId, input) in matches) {
            val item = run.items.find { it.id == itemId } ?: invalid("matches", "UNKNOWN_TEMPLATE_ITEM")
            val ref = input.offer_ref ?: invalid("matches", "OFFER_REQUIRED")
            // The template's own product, or one of the equivalents this run offered for it; sending it is the User's confirmation.
            val exact = item.product_id != null && selected(ref).product?.id == item.product_id
            if (!exact && run.result!!.matches.none { m -> m.template_item_id == itemId && m.candidate_offers.any { it.ref == ref } }) invalid("matches", "NOT_A_MATCH")
            version = addItem(planId, version, input.copy(priority = item.priority)).plan.version
        }
        return plan(planId)
    }
    /**
     * API-ROUTE-01 commit, after the map I/O finished outside any transaction. The Plan must still be the same version/revision,
     * otherwise the computed route is stale and nothing is stored.
     */
    fun saveRoute(id: UUID, expected: Int, revision: Int, start: Coordinate, mode: String,
        planned: com.toked.smartshopping.backend.map.PlannedRoute?, failure: Pair<String, List<String>>?, skipped: List<String> = emptyList()): RouteRun {
        val p = row(id); expect(p, expected)
        if (p.status != PlanStatus.FINALIZED || p.current != revision) throw ApiFailure(409, "INVALID_STATE")
        val runId = UUID.randomUUID(); val now = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MILLIS)
        insertRoute(runId, p, revision, if (planned == null) "FAILED" else "READY", planned?.let { routeView(runId, id, revision, start, mode, it, skipped, now) },
            failure?.first, planned?.missingRetailerIds ?: failure?.second.orEmpty(), now)
        return routeRun(id, runId)
    }
    private fun routeView(runId: UUID, planId: UUID, revision: Int, start: Coordinate, mode: String, route: com.toked.smartshopping.backend.map.PlannedRoute,
        skipped: List<String>, now: Instant): RouteView {
        val missing = route.missingRetailerIds
        return RouteView(runId.toString(), planId.toString(), revision, "READY", mode, start,
            route.stops.mapIndexed { index, stop -> RouteStop(UUID.randomUUID().toString(), index + 1, stop.candidate.retailerId.takeIf { stop.candidate.source != PRIVATE_STORE }, stop.candidate.storeId,
                stop.candidate.name, stop.candidate.address, stop.candidate.location, stop.candidate.source, stop.leg.distanceMeters, stop.leg.durationSeconds) },
            route.line.geometry, route.line.distanceMeters, route.line.durationSeconds, missing,
            listOfNotNull(ShoppingWarning("STORE_NOT_ON_ROUTE", "Chưa tìm thấy chi nhánh cho một số nơi mua; các món đó vẫn có trong danh sách.", missing).takeIf { missing.isNotEmpty() },
                ShoppingWarning("STORE_SKIPPED", "Bạn đã bỏ qua một số nơi mua; các món đó vẫn có trong danh sách.", skipped).takeIf { skipped.isNotEmpty() },
                ShoppingWarning("ESTIMATED_TIME", "Thời gian là ước lượng, không tính tình trạng giao thông hiện tại.")),
            mapAttribution, now.toString())
    }
    private fun insertRoute(id: UUID, p: PlanRow, revision: Int, status: String, view: RouteView?, error: String?, missing: List<String>, now: Instant) {
        execute(c, "INSERT INTO shopping_artifacts(id,plan_id,input_version,kind,status) VALUES (?,?,?,'ROUTE',?)", id, p.id, p.version, status)
        execute(c, "INSERT INTO shopping_routes(id,plan_id,owner_id,plan_revision,payload,error_code,missing_retailer_ids,created_at) VALUES (?,?,?,?,?::jsonb,?,?::jsonb,?)",
            id, p.id, owner, revision, view?.let { shoppingJson.encodeToString(it) }, error, shoppingJson.encodeToString(missing), now)
    }
    /** API-STORE-02 (BR-63, BR-70). The owner always comes from the session; nothing is sent to OSM. */
    fun createPrivateStore(name: String, address: String?, location: Coordinate, confirmDuplicate: Boolean): StoreSnapshot {
        val title = label(name, "name", 200)
        if (!confirmDuplicate) {
            val near = nearbyStores(location)
            if (near.isNotEmpty()) throw ApiFailure(409, "DUPLICATE_STORE", details = buildJsonObject { put("candidates", shoppingJson.encodeToJsonElement(near)) })
        }
        val store = StoreSnapshot(UUID.randomUUID().toString(), 1, null, title, address?.let { label(it, "address", 300) }, location, "USER", "PRIVATE")
        execute(c, "INSERT INTO shopping_stores(id,owner_id,visibility,payload) VALUES (?,?,'PRIVATE',?::jsonb)", store.id, owner, shoppingJson.encodeToString(store))
        return store(store.id)
    }
    /** Stores this User may see within 50 m, nearest first; the box only keeps the scan small. */
    private fun nearbyStores(at: Coordinate): List<StoreSnapshot> = query(c, """SELECT payload,owner_id FROM shopping_stores WHERE deleted_at IS NULL AND (visibility='PUBLIC' OR owner_id=?)
        AND (payload->'location'->>'latitude')::numeric BETWEEN ? AND ? AND (payload->'location'->>'longitude')::numeric BETWEEN ? AND ?""",
        owner, at.latitude - 0.001, at.latitude + 0.001, at.longitude - 0.002, at.longitude + 0.002).use { s -> s.executeQuery().use { r -> buildList {
            while (r.next()) add(shoppingJson.decodeFromString<StoreSnapshot>(r.getString(1)).copy(can_edit = r.getObject("owner_id") == owner))
        } } }.map { it to it.location!!.metersTo(at) }.filter { it.second <= 50 }.sortedBy { it.second }.take(5).map { it.first }
    private fun label(value: String, field: String, max: Int): String = value.trim().also { if (it.isEmpty()) invalid(field, "REQUIRED"); if (it.length > max) invalid(field, "TOO_LONG") }
    /** Every write to a Store: someone else's is 404, a chain's catalog is 403, and the version must be the one the owner saw. */
    private fun ownStore(id: String, expected: Int): StoreSnapshot = store(id).also {
        if (it.visibility != "PRIVATE") throw ApiFailure(403, "READ_ONLY_STORE")
        if (it.version != expected) throw ApiFailure(409, "VERSION_CONFLICT", details = buildJsonObject { put("current_version", it.version) })
    }
    private fun saveStore(store: StoreSnapshot): StoreSnapshot = store.copy(version = store.version + 1).also {
        execute(c, "UPDATE shopping_stores SET payload=?::jsonb WHERE id=? AND owner_id=?", shoppingJson.encodeToString(it.copy(can_edit = false)), it.id, owner)
    }
    /** API-STORE-03. A moved Store makes READY routes through it stale; a route being followed is left alone. */
    fun changePrivateStore(id: String, expected: Int, name: String?, location: Coordinate?, address: String?, changeAddress: Boolean): StoreSnapshot {
        val store = ownStore(id, expected)
        if (location != null && location != store.location) execute(c, """UPDATE shopping_artifacts a SET status='INVALIDATED' FROM shopping_routes r WHERE r.id=a.id AND r.owner_id=? AND a.status='READY'
            AND r.payload->'stops' @> ?::jsonb""", owner, buildJsonArray { addJsonObject { put("store_id", id) } }.toString())
        return saveStore(store.copy(name = name?.let { label(it, "name", 200) } ?: store.name, location = location ?: store.location,
            address = if (changeAddress) address?.let { label(it, "address", 300) } else store.address))
    }
    /** API-STORE-10. Plans still in use keep their Store; finished Plans, Sessions and History keep their own snapshots. */
    fun deletePrivateStore(id: String, expected: Int) {
        ownStore(id, expected)
        val plans = query(c, """SELECT count(*) FROM shopping_plan_selections s JOIN shopping_plans p ON p.id=s.plan_id
            WHERE s.store_id=? AND p.deleted_at IS NULL AND p.status NOT IN ('COMPLETED','CANCELLED','EXPIRED')""", id).use { s -> s.executeQuery().use { it.next(); it.getInt(1) } }
        if (plans > 0) throw ApiFailure(409, "STORE_IN_USE", details = buildJsonObject { put("plan_count", plans) })
        execute(c, "DELETE FROM shopping_offers WHERE kind='PRIVATE' AND store_id=?", id)
        execute(c, "DELETE FROM shopping_store_products WHERE store_id=?", id)
        execute(c, "DELETE FROM shopping_stores s WHERE id=? AND owner_id=? AND NOT EXISTS (SELECT 1 FROM shopping_plan_selections WHERE store_id=s.id)", id, owner)
        execute(c, "UPDATE shopping_stores SET deleted_at=? WHERE id=? AND owner_id=?", clock.instant(), id, owner)
    }
    private fun changed(store: StoreSnapshot, productId: String): StoreProductChange = saveStore(store).let {
        StoreProductChange(it.version, privateProducts(it, null, null, productId, null, 1).single())
    }
    private fun ownProduct(store: StoreSnapshot, id: String): StoreProduct = privateProducts(store, null, null, id, null, 1).firstOrNull() ?: throw ApiFailure(404, "RESOURCE_NOT_FOUND")
    private fun uniqueProduct(storeId: String, except: String?, productId: String?, customName: String?, unit: String) {
        query(c, "SELECT id FROM shopping_store_products WHERE store_id=? AND id IS DISTINCT FROM ? AND ((?::text IS NOT NULL AND product_id=?) OR (lower(custom_name)=lower(?) AND unit=?))",
            storeId, except, productId, productId, customName, unit).use { s -> s.executeQuery().use { r ->
            if (r.next()) throw ApiFailure(409, "DUPLICATE_ITEM", details = buildJsonObject { put("item_id", r.getString(1)) })
        } }
    }
    private fun packageSize(value: String?): java.math.BigDecimal? = value?.let { money.decimal(it, "package_size").also { size -> if (size.signum() <= 0) invalid("package_size", "MUST_BE_POSITIVE") } }
    /** API-STORE-05. The product has no price until API-STORE-07; its own name never becomes a shared Product. */
    fun addStoreProduct(storeId: String, expected: Int, productId: String?, customName: String?, category: String, size: String?, unit: String): StoreProductChange {
        val store = ownStore(storeId, expected)
        if ((productId == null) == (customName == null)) invalid("product_id", "CHOOSE_PRODUCT_OR_CUSTOM_NAME")
        productId?.let { query(c, "SELECT 1 FROM shopping_products WHERE id=?", it).use { s -> s.executeQuery().use { r -> if (!r.next()) invalid("product_id", "UNKNOWN_REFERENCE") } } }
        validateCategories(listOf(category))
        val name = customName?.let { label(it, "custom_name", 200) }; val measure = label(unit, "unit", 30)
        uniqueProduct(storeId, null, productId, name, measure)
        val id = UUID.randomUUID().toString()
        execute(c, "INSERT INTO shopping_store_products(id,store_id,product_id,custom_name,category_id,unit,quantity_step,package_size) VALUES (?,?,?,?,?,?,?,?)",
            id, storeId, productId, name, category, measure, (customQuantitySteps[measure] ?: "1").toBigDecimal(), packageSize(size))
        return changed(store, id)
    }
    /** API-STORE-06. Items already chosen into a Plan, Session or History keep their own snapshot. */
    fun changeStoreProduct(storeId: String, id: String, expected: Int, customName: String?, category: String?, size: String?, changeSize: Boolean, unit: String?, status: String?): StoreProductChange {
        val store = ownStore(storeId, expected); val old = ownProduct(store, id)
        if (customName != null && old.product_id != null) invalid("custom_name", "NOT_ALLOWED")
        category?.let { validateCategories(listOf(it)) }
        if (status != null && status !in setOf("ACTIVE", "INACTIVE")) invalid("status", "INVALID_ENUM")
        val name = customName?.let { label(it, "custom_name", 200) } ?: old.custom_name; val measure = unit?.let { label(it, "unit", 30) } ?: old.unit
        uniqueProduct(storeId, id, null, name, measure)
        execute(c, "UPDATE shopping_store_products SET custom_name=?,category_id=?,unit=?,quantity_step=?,package_size=?,status=? WHERE id=? AND store_id=?", name, category ?: old.category_id, measure,
            (customQuantitySteps[measure] ?: "1").toBigDecimal(), packageSize(if (changeSize) size else old.package_size), status ?: old.status, id, storeId)
        return changed(store, id)
    }
    /** API-STORE-07: one current price per product. The source is always the User, never the client's claim. */
    fun setStoreOffer(storeId: String, id: String, expected: Int, price: String, currency: String, observedAt: String, stock: StockStatus): StoreProductChange {
        val store = ownStore(storeId, expected); val product = ownProduct(store, id)
        val amount = money.amount(price, currency); val now = clock.instant()
        val observed = try { Instant.parse(observedAt) } catch (_: java.time.format.DateTimeParseException) { invalid("observed_at", "INVALID_TIMESTAMP") }
        // Phone clocks run a little ahead; anything more than that is a future price.
        if (observed > now.plusSeconds(300)) invalid("observed_at", "IN_THE_FUTURE")
        val offer = Offer(OfferRef(OfferKind.PRIVATE, id), "user_${UUID.randomUUID()}", store_product_id = id, store_id = storeId, price = amount.toPlainString(), currency = currency,
            source = "USER", observed_at = minOf(observed, now).toString(), price_scope = PriceScope.USER_ENTERED, freshness = Freshness.FRESH, stock_status = stock,
            warnings = listOf(ShoppingWarning("USER_ENTERED_PRICE", "Giá bạn tự nhập, cửa hàng chưa xác nhận.")))
        execute(c, """INSERT INTO shopping_offers(kind,id,product_id,store_id,store_product_id,currency,payload) VALUES ('PRIVATE',?,?,?,?,?,?::jsonb)
            ON CONFLICT(kind,id) DO UPDATE SET currency=EXCLUDED.currency,payload=EXCLUDED.payload""", id, product.product_id, storeId, id, currency, shoppingJson.encodeToString(offer))
        return changed(store, id)
    }
    /** API-STORE-09. */
    fun removeStoreOffer(storeId: String, id: String, expected: Int): StoreProductChange {
        val store = ownStore(storeId, expected); ownProduct(store, id)
        execute(c, "DELETE FROM shopping_offers WHERE kind='PRIVATE' AND store_id=? AND store_product_id=?", storeId, id)
        return changed(store, id)
    }
    /** API-STORE-08. Items refer to offers without a foreign key, so their snapshots survive this. */
    fun removeStoreProduct(storeId: String, id: String, expected: Int): StoreProductRemoval {
        val store = ownStore(storeId, expected); ownProduct(store, id)
        execute(c, "DELETE FROM shopping_offers WHERE kind='PRIVATE' AND store_id=? AND store_product_id=?", storeId, id)
        execute(c, "DELETE FROM shopping_store_products WHERE store_id=? AND id=?", storeId, id)
        return StoreProductRemoval(saveStore(store).version, id)
    }
    /** Dependency marker only; no optimization/routing provider is executed here. */
    fun registerArtifact(id: UUID, expected: Int, kind: String, status: String): UUID {
        val p = row(id); expect(p, expected)
        if (kind !in setOf("SUGGESTION", "OPTIMIZATION", "ROUTE")) invalid("kind", "INVALID_ENUM")
        if (status !in setOf("QUEUED", "RUNNING", "SUCCEEDED", "FAILED", "READY", "ACTIVE", "COMPLETED")) invalid("status", "INVALID_ENUM")
        val artifactId = UUID.randomUUID()
        execute(c, "INSERT INTO shopping_artifacts(id,plan_id,input_version,kind,status) VALUES (?,?,?,?,?)", artifactId, id, p.version, kind, status)
        return artifactId
    }
}
