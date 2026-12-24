package com.toked.smartshopping.backend.shopping

import com.toked.smartshopping.backend.*
import com.toked.smartshopping.backend.map.metersTo
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.sql.Connection
import java.time.Clock
import java.time.Instant
import java.util.UUID

data class MutationRequest(val method: String, val path: String, val key: String, val body: JsonElement, val query: JsonObject = JsonObject(emptyMap()))
data class MutationResult(val status: Int, val data: JsonElement = JsonNull, val location: String? = null)

internal val shoppingJson = Json { encodeDefaults = true; explicitNulls = true }

/** Server-side boundary. Blocks are trusted services; it deliberately registers no HTTP routes. */
class ShoppingData(private val db: Database, private val auth: AuthService, private val clock: Clock = Clock.systemUTC(),
    private val customQuantitySteps: Map<String, String> = emptyMap()) {
    fun <T> read(access: String, action: ShoppingRead.() -> T): T = db.transaction { c ->
        ShoppingRead(c, auth.authenticatedOwner(c, access), clock).action()
    }

    fun mutate(access: String, request: MutationRequest, action: ShoppingWrite.() -> MutationResult): MutationResult = db.transaction { c ->
        // Auth locks the account before its session. Reuse that ordering for all shopping mutations.
        val owner = auth.authenticatedOwner(c, access)
        val read = ShoppingRead(c, owner)
        if (request.method !in setOf("POST", "PATCH", "PUT", "DELETE") || !request.path.startsWith("/") || request.path.startsWith("/auth/"))
            throw ApiFailure(400, "MALFORMED_REQUEST")
        // A replay still has to pass current resource ownership, before looking at its cached response.
        if (request.path.startsWith("/plans/")) read.plan(parseId(request.path.split('/')[2]))
        if (request.path.startsWith("/shopping-sessions/")) read.sessionRow(parseId(request.path.split('/')[2]))
        if (request.path.startsWith("/private-stores/")) read.store(request.path.split('/')[2])
        if (request.key.isBlank()) throw ApiFailure(400, "IDEMPOTENCY_KEY_REQUIRED")
        if (request.key.length > 200) invalid("Idempotency-Key", "TOO_LONG")
        val hash = Security().digest(canonical(buildJsonObject { put("body", request.body); put("query", request.query) }).toString())
        val now = clock.instant()
        execute(c, "DELETE FROM shopping_mutations WHERE owner_id=? AND created_at < ?", owner, now.minusSeconds(86400))
        query(c, "SELECT * FROM shopping_mutations WHERE owner_id=? AND method=? AND path=? AND request_key=?",
            owner, request.method, request.path, request.key).use { s -> s.executeQuery().use { r ->
            if (r.next()) {
                if (r.getString("request_hash") != hash) throw ApiFailure(409, "IDEMPOTENCY_KEY_REUSED")
                return@transaction MutationResult(r.getInt("status"), shoppingJson.parseToJsonElement(r.getString("data")), r.getString("location"))
            }
        } }
        val result = ShoppingWrite(c, owner, clock, customQuantitySteps).action()
        require(result.status in 200..299)
        businessResult(result.data)
        execute(c, "INSERT INTO shopping_mutations(owner_id,method,path,request_key,request_hash,status,data,location,created_at) VALUES (?,?,?,?,?,?,?::jsonb,?,?)",
            owner, request.method, request.path, request.key, hash, result.status, result.data.toString(), result.location, now)
        result
    }
    private fun businessResult(value: JsonElement) {
        when (value) {
            is JsonObject -> value.forEach { (key, item) ->
                require(key.lowercase(java.util.Locale.ROOT) !in setOf("password", "password_hash", "access_token", "refresh_token", "id_token", "reset_token", "authorization")) {
                    "Credentials cannot enter a shopping replay record"
                }
                businessResult(item)
            }
            is JsonArray -> value.forEach(::businessResult)
            is JsonPrimitive -> Unit
        }
    }
    private fun canonical(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.toSortedMap().mapValues { canonical(it.value) })
        is JsonArray -> JsonArray(value.map(::canonical))
        is JsonPrimitive -> value
    }
}

internal const val OSM_STORE = "geoapify:"
internal const val PRIVATE_STORE = "PRIVATE_STORE"
internal fun parseId(value: String): UUID = try { UUID.fromString(value) } catch (_: IllegalArgumentException) { throw ApiFailure(404, "RESOURCE_NOT_FOUND") }
internal data class PlanRow(val id: UUID, val version: Int, val revision: Int, val current: Int?, val currency: String, val budget: String,
    val maxStores: Int, val status: PlanStatus, val catalog: CatalogStatus, val created: String, val updated: String)
internal data class ItemRecord(val item: ShoppingItem, val product: Product?, val store: StoreSnapshot?, val step: String)
internal data class SelectedOffer(val offer: Offer, val product: Product?, val store: StoreSnapshot?, val customName: String?, val unit: String, val step: String, val category: String)

open class ShoppingRead internal constructor(protected val c: Connection, protected val owner: UUID, protected val clock: Clock = Clock.systemUTC()) {
    protected val money: MoneyRules by lazy {
        MoneyRules(query(c, "SELECT code,minor_units FROM shopping_currencies").use { s -> s.executeQuery().use { r -> buildMap {
            while (r.next()) put(r.getString(1), r.getInt(2))
        } } })
    }
    /** Every Plan read goes through here, so a deleted Plan is 404 everywhere; Session/History/Template do not need the Plan row. */
    internal fun row(id: UUID): PlanRow = query(c, "SELECT * FROM shopping_plans WHERE id=? AND owner_id=? AND deleted_at IS NULL FOR UPDATE", id, owner).use { s ->
        s.executeQuery().use { r ->
            if (!r.next()) throw ApiFailure(404, "RESOURCE_NOT_FOUND")
            PlanRow(id, r.getInt("version"), r.getInt("revision"), r.getObject("current_finalized_revision") as Int?, r.getString("currency"),
                r.getBigDecimal("budget").toPlainString(), r.getInt("max_stores"), PlanStatus.valueOf(r.getString("status")), CatalogStatus.valueOf(r.getString("catalog_status")),
                r.instant("created_at").toString(), r.instant("updated_at").toString())
        }
    }
    internal fun selections(id: UUID): List<Selection> = query(c, "SELECT retailer_id,store_id FROM shopping_plan_selections WHERE plan_id=? ORDER BY position", id).use { s ->
        s.executeQuery().use { r -> buildList { while (r.next()) add(Selection(r.getString(1), r.getString(2))) } }
    }
    internal fun categories(id: UUID): List<String> = query(c, "SELECT category_id FROM shopping_plan_categories WHERE plan_id=? ORDER BY category_id", id).use { s ->
        s.executeQuery().use { r -> buildList { while (r.next()) add(r.getString(1)) } }
    }
    internal fun records(id: UUID, currency: String): List<ItemRecord> = query(c, "SELECT * FROM shopping_items WHERE plan_id=? ORDER BY id", id).use { s -> s.executeQuery().use { r -> buildList {
        while (r.next()) {
            val offer = r.getString("selected_price_snapshot")?.let { shoppingJson.decodeFromString<Offer>(it) }
            if (offer != null && offer.currency != currency) invalid("currency", "CURRENCY_MISMATCH")
            val quantity = r.getBigDecimal("quantity").stripTrailingZeros().toPlainString()
            val item = ShoppingItem(r.uuid("id").toString(), r.getString("product_id"), r.getString("custom_name"), offer?.ref, quantity,
                r.getString("unit"), Priority.valueOf(r.getString("priority")), offer, money.subtotal(offer?.price, quantity, currency))
            add(ItemRecord(item, r.getString("product_snapshot")?.let { shoppingJson.decodeFromString<Product>(it) },
                r.getString("store_snapshot")?.let { shoppingJson.decodeFromString<StoreSnapshot>(it) }, r.getBigDecimal("quantity_step").toPlainString()))
        }
    } } }
    fun plan(id: UUID): PlanView {
        val p = row(id)
        val items = records(id, p.currency).map { it.item }
        val summary = money.summary(p.budget, p.currency, items.map { it.id to it.subtotal })
        return PlanView(Plan(id.toString(), p.version, p.revision, p.status, p.currency, summary.budget, selections(id), categories(id),
            p.maxStores, summary, p.catalog, p.created, p.updated), items, p.current, warnings = summary.warnings)
    }
    internal fun plans(status: String?, limit: Int, cursor: String?): Page<Plan> {
        pageLimit(limit)
        if (status != null && PlanStatus.entries.none { it.name == status }) invalid("status", "INVALID_ENUM")
        val token = ShoppingCursor(listOf(owner.toString(), "plans", status), cursor)
        val after = timeCursor(token.after)
        val ids = query(c, "SELECT id FROM shopping_plans WHERE owner_id=? AND deleted_at IS NULL AND (?::text IS NULL OR status=?) AND (?::timestamptz IS NULL OR (created_at,id)<(?::timestamptz,?::uuid)) ORDER BY created_at DESC,id DESC LIMIT ?",
            owner, status, status, after?.first, after?.first, after?.second, limit + 1).use { s -> s.executeQuery().use { r -> buildList { while (r.next()) add(r.uuid("id")) } } }
        val items = ids.take(limit).map { plan(it).plan }
        return Page(items, if (ids.size > limit) token.next("${items.last().created_at}|${items.last().id}") else null)
    }
    /** "<timestamp>|<uuid>" keyset position shared by the newest-first lists. */
    private fun timeCursor(value: String?): Pair<Instant, UUID>? = value?.let {
        val pieces = it.split('|')
        if (pieces.size != 2) throw ApiFailure(400, "INVALID_CURSOR")
        try { Instant.parse(pieces[0]) to UUID.fromString(pieces[1]) }
        catch (_: java.time.format.DateTimeParseException) { throw ApiFailure(400, "INVALID_CURSOR") }
        catch (_: IllegalArgumentException) { throw ApiFailure(400, "INVALID_CURSOR") }
    }
    internal data class SessionRow(val id: UUID, val planId: UUID, val revision: Int, val version: Int, val status: String,
        val currency: String, val budget: String, val initialItems: String)
    internal fun sessionRow(id: UUID, lock: Boolean = false): SessionRow =
        query(c, "SELECT * FROM shopping_sessions WHERE id=? AND owner_id=?" + if (lock) " FOR UPDATE" else "", id, owner).use { s -> s.executeQuery().use { r ->
            if (!r.next()) throw ApiFailure(404, "RESOURCE_NOT_FOUND")
            SessionRow(id, r.uuid("plan_id"), r.getInt("plan_revision"), r.getInt("version"), r.getString("status"), r.getString("currency"),
                r.getBigDecimal("budget").toPlainString(), r.getString("initial_items"))
        } }
    /** The snapshot column is immutable; only the outcome column moves. */
    internal fun sessionItems(id: UUID): List<SessionItemSnapshot> = query(c, "SELECT snapshot,status FROM shopping_session_items WHERE session_id=? ORDER BY id", id).use { s ->
        s.executeQuery().use { r -> buildList {
            while (r.next()) add(shoppingJson.decodeFromString<SessionItemSnapshot>(r.getString(1)).copy(status = ItemOutcome.valueOf(r.getString(2))))
        } }
    }
    internal fun historyId(sessionId: UUID): String? = query(c, "SELECT id FROM shopping_history WHERE session_id=? AND owner_id=?", sessionId, owner).use { s ->
        s.executeQuery().use { r -> if (r.next()) r.uuid("id").toString() else null }
    }
    /** API-SESSION-02. Active budget = PENDING + PURCHASED; purchased_total = PURCHASED only; a missing price is never 0. */
    fun session(id: UUID): SessionView {
        val s = sessionRow(id); val items = sessionItems(id)
        val active = money.sessionSummary(s.budget, s.currency, items)
        val purchased = money.sessionSummary(s.budget, s.currency, items, purchasedOnly = true)
        val route = sessionRoute(id)?.let { shoppingJson.encodeToJsonElement(it).jsonObject }
        return SessionView(id.toString(), s.version, s.planId.toString(), s.revision, s.status, items, route, active, purchased.selected_total,
            purchased.is_complete, purchased.missing_price_item_ids, historyId(id), active.warnings)
    }
    /** API-HISTORY-02: the stored snapshot, never re-hydrated from current prices. */
    fun history(id: UUID): HistorySnapshot = query(c, "SELECT payload FROM shopping_history WHERE id=? AND owner_id=?", id, owner).use { s -> s.executeQuery().use { r ->
        if (!r.next()) throw ApiFailure(404, "RESOURCE_NOT_FOUND")
        shoppingJson.decodeFromString(r.getString(1))
    } }
    /** API-HISTORY-01, newest first. completed_at is written with millisecond precision, so the cursor compares exactly. */
    internal fun histories(from: String?, to: String?, limit: Int, cursor: String?): Page<HistorySnapshot> {
        pageLimit(limit)
        fun time(value: String?, field: String) = value?.let { try { Instant.parse(it) } catch (_: java.time.format.DateTimeParseException) { invalid(field, "INVALID_TIMESTAMP") } }
        val start = time(from, "from"); val end = time(to, "to")
        val token = ShoppingCursor(listOf(owner.toString(), "histories", from, to), cursor)
        val after = timeCursor(token.after)
        val rows = query(c, """SELECT payload FROM shopping_history WHERE owner_id=?
            AND (?::timestamptz IS NULL OR (payload->>'completed_at')::timestamptz>=?) AND (?::timestamptz IS NULL OR (payload->>'completed_at')::timestamptz<=?)
            AND (?::timestamptz IS NULL OR ((payload->>'completed_at')::timestamptz,id)<(?::timestamptz,?::uuid))
            ORDER BY (payload->>'completed_at')::timestamptz DESC,id DESC LIMIT ?""",
            owner, start, start, end, end, after?.first, after?.first, after?.second, limit + 1).use { s -> s.executeQuery().use { r -> buildList {
                while (r.next()) add(shoppingJson.decodeFromString<HistorySnapshot>(r.getString(1)))
            } } }
        val items = rows.take(limit)
        return Page(items, if (rows.size > limit) token.next("${items.last().completed_at}|${items.last().id}") else null)
    }
    private fun template(r: java.sql.ResultSet) = Template(r.uuid("id").toString(), r.getInt("version"), r.getString("name"),
        r.getObject("source_plan_id")?.toString(), r.getObject("source_history_id")?.toString(),
        shoppingJson.decodeFromString(r.getString("items")), r.instant("created_at").toString())
    /** API-TEMPLATE-03. */
    fun template(id: UUID): Template = query(c, "SELECT * FROM shopping_templates WHERE id=? AND owner_id=?", id, owner).use { s -> s.executeQuery().use { r ->
        if (!r.next()) throw ApiFailure(404, "RESOURCE_NOT_FOUND")
        template(r)
    } }
    /** API-TEMPLATE-02, newest first. */
    internal fun templates(q: String?, limit: Int, cursor: String?): Page<Template> {
        pageLimit(limit); searchQuery(q)
        val token = ShoppingCursor(listOf(owner.toString(), "templates", q), cursor)
        val after = timeCursor(token.after)
        val rows = query(c, """SELECT * FROM shopping_templates WHERE owner_id=? AND (?::text IS NULL OR position(lower(?) in lower(name))>0)
            AND (?::timestamptz IS NULL OR (created_at,id)<(?::timestamptz,?::uuid)) ORDER BY created_at DESC,id DESC LIMIT ?""",
            owner, q, q, after?.first, after?.first, after?.second, limit + 1).use { s -> s.executeQuery().use { r -> buildList { while (r.next()) add(template(r)) } } }
        val items = rows.take(limit)
        return Page(items, if (rows.size > limit) token.next("${items.last().created_at}|${items.last().id}") else null)
    }
    /**
     * API-TEMPLATE-06. Status follows the new Plan's catalog refresh; matching reads the refreshed cache in the Plan's context.
     * The same product is EXACT; otherwise products with the same name words are EQUIVALENT and wait for the User; the rest stay MISSING (never priced as 0).
     */
    fun templateRun(planId: UUID, runId: UUID): TemplateReuseRun {
        val (input, items, created) = query(c, "SELECT input_version,items,created_at FROM shopping_template_runs WHERE id=? AND plan_id=? AND owner_id=?", runId, planId, owner).use { s ->
            s.executeQuery().use { r ->
                if (!r.next()) throw ApiFailure(404, "RESOURCE_NOT_FOUND")
                Triple(r.getInt("input_version"), shoppingJson.decodeFromString<List<TemplateItem>>(r.getString("items")), r.instant("created_at"))
            }
        }
        val plan = plan(planId).plan
        val (status, result, error) = when (plan.catalog_status) {
            CatalogStatus.LOADING -> Triple("RUNNING", null, null)
            CatalogStatus.FAILED -> Triple("FAILED", null, RunError("CATALOG_UNAVAILABLE", "Chưa tải được sản phẩm của nơi mua. Mở kế hoạch để thử tải lại."))
            else -> {
                val retailers = plan.selections.mapNotNull { it.retailer_id }.distinct()
                val matches = items.map { item ->
                    val exact = item.product_id?.let { templateOffers("o.product_id=?", retailers, plan, it) }.orEmpty()
                    // The saved quantity must also be sellable in the other product's step, or accepting it would fail.
                    val similar = if (exact.isNotEmpty()) emptyList() else templateOffers("p.match_key=shopping_match_key(?)", retailers, plan, item.name)
                        .filter { item.quantity.toBigDecimal().remainder(it.product!!.quantity_step.toBigDecimal()).signum() == 0 }
                    when {
                        exact.isNotEmpty() -> TemplateMatch(item.id, MatchType.EXACT, exact, false)
                        similar.isNotEmpty() -> TemplateMatch(item.id, MatchType.EQUIVALENT, similar, true)
                        else -> TemplateMatch(item.id, MatchType.MISSING, emptyList(), false)
                    }
                }
                val missing = matches.filter { it.match_type == MatchType.MISSING }.map { it.template_item_id }
                Triple("SUCCEEDED", TemplateReuseResult(plan, matches, listOfNotNull(ShoppingWarning("TEMPLATE_ITEMS_MISSING",
                    "Một số món trong mẫu chưa có ở nơi mua và nhóm hàng đã chọn; hãy tìm trong danh mục.", missing).takeIf { missing.isNotEmpty() })), null)
            }
        }
        return TemplateReuseRun(runId.toString(), resource_id = planId.toString(), status = status, input_version = input, result = result, error = error,
            created_at = created.toString(), expires_at = created.plusSeconds(86400).toString(), items = items)
    }
    /** The list with current prices, and for each item the same goods (same name words and sizes) at the Plan's places. */
    internal data class PricedList(val state: ReviewState, val items: List<PricedItem>)
    private fun pricedList(id: UUID): PricedList {
        val p = row(id)
        val now = clock.instant(); val state = reviewState(id, now); val plan = state.review.view.plan
        val steps = records(id, p.currency).associate { it.item.id to it.step.toBigDecimal() }
        return PricedList(state, state.review.view.items.map { item ->
            val own = item.selected_price_snapshot?.expireAt(now); val product = own?.product; val step = steps.getValue(item.id)
            // shortcut: a product of the User's own Store is only matched with itself, not with the same name in a chain; match names when asked for.
            val offers = if (product == null || own.ref.kind == OfferKind.PRIVATE) emptyList() else
                templateOffers("p.match_key=shopping_match_key(?)", plan.selections.mapNotNull { it.retailer_id }.distinct(), plan, product.name).filter { offer ->
                    val other = offer.product!!
                    offer.ref != own.ref && plan.canSell(offer) &&
                        other.unit == item.unit && other.quantity_step.toBigDecimal().compareTo(step) == 0 && packSizes(other) == packSizes(product)
                }
            PricedItem(item.copy(selected_price_snapshot = own), step, offers)
        })
    }
    /** What chosenOffer would accept now, with a price that may be compared (BR-27). */
    private fun Plan.canSell(offer: Offer) = offer.comparable && offer.freshness != Freshness.UNKNOWN && !offer.source.isNullOrBlank() && selections.any { it.covers(offer) }
    /**
     * SUGGEST-01, without AI: goods bought before (most often first, then most recent), then the profile's preferred brands and categories.
     * Avoided brands/categories and goods already on the list are left out; each suggestion is the cheapest usable offer.
     */
    protected fun suggestions(id: UUID): SuggestionResult {
        val view = plan(id); val plan = view.plan; val retailers = plan.selections.mapNotNull { it.retailer_id }.distinct()
        val (categories, brands, noCategories, noBrands) = query(c, "SELECT preferred_category_ids,preferred_brand_ids,avoided_category_ids,avoided_brand_ids FROM profiles WHERE user_id=?", owner).use { s ->
            s.executeQuery().use { r -> if (r.next()) (1..4).map { r.getArray(it) } else List(4) { c.createArrayOf("text", emptyArray<String>()) } } }
        fun offers(match: String, vararg values: Any?) = templateOffers("$match AND NOT e.category_ids && ?::text[] AND NOT coalesce(p.brand_id,'')=ANY(?::text[])", retailers, plan, *values, noCategories, noBrands).filter { plan.canSell(it) }
        val taken = view.items.mapNotNull { it.selected_price_snapshot?.product?.let(::goods) }.toMutableSet()
        val found = mutableListOf<Suggestion>()
        fun suggest(offer: Offer, quantity: String, priority: Priority, reason: String) {
            if (found.size == 10 || !taken.add(goods(offer.product!!))) return
            val cost = money.subtotal(offer.price, quantity, plan.currency)!!
            found += Suggestion("suggestion-${found.size + 1}", offer.ref, offer.version, offer.product, quantity, priority, reason, cost,
                listOfNotNull(ShoppingWarning("OVER_BUDGET", "Thêm món này sẽ vượt ngân sách.").takeIf { cost.toBigDecimal() > plan.budget_summary.remaining_budget.toBigDecimal() }), offer)
        }
        // shortcut: only the 100 latest purchases count; page through histories when someone shops more than that.
        histories(null, null, 100, null).items.flatMap { h -> h.final_items.filter { it.status == ItemOutcome.PURCHASED && it.product_snapshot != null }.distinctBy { goods(it.product_snapshot!!) } }
            .groupBy { goods(it.product_snapshot!!) }.values.sortedByDescending { it.size }.forEach { bought ->
                val last = bought.first(); val product = last.product_snapshot!!
                if (found.size < 10 && goods(product) !in taken) offers("p.match_key=shopping_match_key(?)", product.name).firstOrNull { it.product!!.let { p -> p.unit == last.unit && goods(p) == goods(product) &&
                    last.quantity.toBigDecimal().remainder(p.quantity_step.toBigDecimal()).signum() == 0 } }?.let { suggest(it, last.quantity, last.priority, "Đã mua ${bought.size} lần") }
            }
        fun one(offer: Offer) = offer.product!!.quantity_step.let { if (java.math.BigDecimal.ONE.remainder(it.toBigDecimal()).signum() == 0) "1" else it }
        // Two per category, so one cheap category cannot fill the list.
        fun prefer(match: String, ids: java.sql.Array, reason: String) = if (found.size == 10) Unit else offers(match, ids).groupBy { it.product!!.category_id }.values.flatMap { it.take(2) }.forEach { suggest(it, one(it), Priority.OPTIONAL, reason) }
        prefer("p.brand_id=ANY(?::text[])", brands, "Thương hiệu bạn ưa thích"); prefer("e.category_ids && ?::text[]", categories, "Nhóm hàng bạn ưa thích")
        return SuggestionResult(found, plan.version)
    }
    private fun listWarnings(priced: PricedList, untouched: List<String>) = priced.state.review.view.warnings.filter { it.code !in setOf("OVER_BUDGET", "UNKNOWN_PRICE") } +
        listOfNotNull(ShoppingWarning("PRICE_NOT_COMPARABLE", "Một số món chưa có giá, hết hàng hoặc giá đã quá 7 ngày nên không được so sánh.", untouched).takeIf { untouched.isNotEmpty() })
    /** API-COMPARE-02. */
    fun basketComparison(id: UUID): BasketComparison {
        val priced = pricedList(id); val plan = priced.state.review.view.plan
        return BasketComparison(plan.version, baskets(priced.items, plan.selections, plan.currency, money),
            listWarnings(priced, priced.items.filter { it.item.selected_price_snapshot?.comparable != true && it.offers.isEmpty() }.map { it.item.id }))
    }
    /** The Plan's places for a travel estimate, keyed like the optimizer's places. */
    internal fun selectionTargets(id: UUID, expected: Int): List<com.toked.smartshopping.backend.map.StopTarget> {
        // Refuse a list that cannot be optimized before any map call is spent on it.
        if (reviewState(id, clock.instant()).review.plan_version != expected) throw ApiFailure(409, "VERSION_CONFLICT", details = buildJsonObject { put("current_version", row(id).version) })
        return selections(id).map { place ->
            val store = place.store_id?.let(::store)
            com.toked.smartshopping.backend.map.StopTarget(place.key, place.retailer_id?.let(::retailerName) ?: store!!.name, store?.location?.let {
                com.toked.smartshopping.backend.map.StopCandidate(place.key, store.id, store.name, store.address, it, "PLAN_STORE") })
        }
    }
    internal fun optimization(id: UUID, mode: String, travel: Map<Set<String>, com.toked.smartshopping.backend.map.Leg>): Pair<String, OptimizationResult> {
        val priced = pricedList(id); val review = priced.state.review; val plan = review.view.plan
        val optimizer = Optimizer(priced.items, plan.selections, plan.max_stores, plan.budget, plan.currency, money, travel)
        val options = optimizer.options(mode)
        return review.review_id to OptimizationResult(plan.version, options, listWarnings(priced, optimizer.untouched) +
            listOfNotNull(ShoppingWarning("NO_VALID_OPTIONS", "Chưa có cách nào tốt hơn danh sách hiện tại với giá đang có.").takeIf { options.isEmpty() }))
    }
    /** API-OPT-02 and API-SUGGEST-02. A changed Plan makes the run INVALIDATED and hides its result. */
    fun planRun(planId: UUID, runId: UUID, kind: String): PlanRun = query(c, """SELECT r.payload,r.created_at,a.status,a.input_version FROM shopping_runs r
        JOIN shopping_artifacts a ON a.id=r.id JOIN shopping_plans p ON p.id=r.plan_id WHERE r.id=? AND r.plan_id=? AND r.owner_id=? AND a.kind=? AND p.deleted_at IS NULL""", runId, planId, owner, kind).use { s ->
        s.executeQuery().use { r ->
            if (!r.next()) throw ApiFailure(404, "RESOURCE_NOT_FOUND")
            val status = r.getString("status"); val created = r.instant("created_at")
            PlanRun(runId.toString(), kind, planId.toString(), status, r.getInt("input_version"),
                r.getString("payload").takeIf { status == "SUCCEEDED" }?.let { shoppingJson.parseToJsonElement(it).jsonObject },
                created_at = created.toString(), expires_at = created.plusSeconds(86400).toString())
        }
    }
    /** Same visibility rules as the catalog page: active entries in the Plan's retailers/categories, legacy price scope hidden. */
    private fun templateOffers(match: String, retailers: List<String>, plan: Plan, vararg values: Any?): List<Offer> =
        query(c, """SELECT o.payload,p.payload AS product FROM catalog_entries e JOIN shopping_offers o ON o.kind='CATALOG' AND o.id=e.offer_id
            JOIN shopping_products p ON p.id=o.product_id WHERE e.active AND $match AND e.retailer_id=ANY(?::text[]) AND e.category_ids && ?::text[]
            AND o.currency=? ORDER BY o.id""", *values, c.createArrayOf("text", retailers.toTypedArray()), c.createArrayOf("text", plan.category_ids.toTypedArray()), plan.currency).use { s ->
            s.executeQuery().use { r -> buildList {
                while (r.next()) {
                    var offer = shoppingJson.decodeFromString<Offer>(r.getString(1)).copy(product = shoppingJson.decodeFromString<Product>(r.getString(2)))
                    if (!offer.version.startsWith("cf_price2_")) offer = offer.copy(price = null)
                    if (offer.stock_status != StockStatus.OUT_OF_STOCK) add(offer.expireAt(clock.instant()))
                }
            } }.sortedWith(compareBy<Offer> { !it.comparable }.thenBy(nullsLast()) { it.price?.toBigDecimal() })
        }
    /**
     * API-ROUTE-01 input, read before any map I/O. Stops come from the finalized allocation (custom items have no place and stay
     * checklist-only). A retailer-wide allocation is searched by name; a placed point or a Plan branch with coordinates is kept as is.
     */
    /** `expected`/`revision` null = the read-only candidates call, which only needs the current finalized revision. Skipped retailers are left out. */
    internal fun routeTargets(planId: UUID, expected: Int?, revision: Int?, manual: Map<String, ChosenStop>, skipped: Set<String> = emptySet()): List<com.toked.smartshopping.backend.map.StopTarget> {
        val p = row(planId)
        if (expected != null && p.version != expected) throw ApiFailure(409, "VERSION_CONFLICT", details = buildJsonObject { put("current_version", p.version) })
        if (p.status != PlanStatus.FINALIZED || p.current == null || (revision != null && p.current != revision)) throw ApiFailure(409, "INVALID_STATE")
        val snapshot = revision(planId, p.current)
        val all = snapshot.allocations.mapNotNull { it.retailer_id ?: snapshot.stores.find { s -> s.id == it.store_id }?.retailer_id ?: it.store_id }.distinct()
        if (!all.containsAll(manual.keys)) invalid("manual_stops", "OUTSIDE_PLAN_CONTEXT")
        if (!all.containsAll(skipped)) invalid("skipped_retailer_ids", "OUTSIDE_PLAN_CONTEXT")
        if (manual.keys.any { it in skipped }) invalid("skipped_retailer_ids", "CHOSEN_AND_SKIPPED")
        val retailers = all - skipped
        if (retailers.isEmpty()) throw ApiFailure(422, "NO_ROUTE_STOPS")
        return retailers.map { id ->
            // The User's own Store is where its owner put it now, not where it was when the Plan was finalized.
            if (snapshot.stores.any { it.id == id && it.visibility == "PRIVATE" }) return@map privateTarget(id)
            val name = retailerName(id)
            val branch = snapshot.allocations.firstNotNullOfOrNull { a -> snapshot.stores.find { it.id == a.store_id && it.retailer_id == id && it.location != null } }
            val fixed = manual[id]?.let { com.toked.smartshopping.backend.map.StopCandidate(id, null, it.name ?: name, it.address, it.location,
                    it.placeId?.let { place -> "GEOAPIFY:$place" } ?: "MANUAL") }
                ?: branch?.let { com.toked.smartshopping.backend.map.StopCandidate(id, it.id, it.name, it.address, it.location!!, "PLAN_STORE") }
            com.toked.smartshopping.backend.map.StopTarget(id, name, fixed)
        }
    }
    private fun privateTarget(id: String) = store(id).let { com.toked.smartshopping.backend.map.StopTarget(id, it.name, it.location?.let { point ->
        com.toked.smartshopping.backend.map.StopCandidate(id, id, it.name, it.address, point, PRIVATE_STORE) }) }
    /** Active chains as search targets, in the caller's order. */
    internal fun mapTargets(ids: List<String>): List<com.toked.smartshopping.backend.map.StopTarget> {
        if (ids.size !in 1..3 || ids.distinct().size != ids.size) invalid("retailer_ids", "INVALID_SELECTION")
        return ids.map { id -> query(c, "SELECT name FROM shopping_retailers WHERE id=? AND status='ACTIVE'", id).use { s -> s.executeQuery().use { r ->
            if (r.next()) com.toked.smartshopping.backend.map.StopTarget(id, r.getString(1)) else invalid("retailer_ids", "UNKNOWN_REFERENCE")
        } } }
    }
    /**
     * Gives OSM branches found through Places a Store ID of ours, so they can be opened, shopped and routed to. A branch of the same
     * chain within 100 m is the same shop (provider place ids can change).
     */
    internal fun branchStores(retailerId: String, found: List<Pair<String, StoreSnapshot>>): List<StoreSnapshot> {
        val known = query(c, "SELECT payload FROM shopping_stores WHERE retailer_id=? AND visibility='PUBLIC' AND jsonb_typeof(payload->'location')='object'", retailerId).use { s ->
            s.executeQuery().use { r -> buildList { while (r.next()) add(shoppingJson.decodeFromString<StoreSnapshot>(r.getString(1))) } } }.toMutableList()
        return found.map { (placeId, place) ->
            known.firstOrNull { it.location!!.metersTo(place.location!!) <= 100 } ?: place.copy(id = "$OSM_STORE$placeId", retailer_id = retailerId).also {
                execute(c, "INSERT INTO shopping_stores(id,retailer_id,visibility,payload) VALUES (?,?,'PUBLIC',?::jsonb) ON CONFLICT(id) DO NOTHING", it.id, retailerId, shoppingJson.encodeToString(it))
                known += it
            }
        }
    }
    private fun retailerName(id: String) = query(c, "SELECT name FROM shopping_retailers WHERE id=?", id).use { s -> s.executeQuery().use { r -> if (r.next()) r.getString(1) else id } }
    protected fun routeError(code: String) = RunError(code, when (code) {
        "NO_STORE_FOUND" -> "Không tìm thấy chi nhánh gần điểm xuất phát. Chạm lên bản đồ để đặt vị trí cửa hàng."
        "ROUTE_UNAVAILABLE" -> "Không tìm được đường đi qua các cửa hàng. Danh sách mua vẫn dùng được."
        else -> "Chưa kết nối được dịch vụ bản đồ. Thử lại sau; danh sách mua vẫn dùng được."
    })
    /** API-ROUTE-02. Lifecycle is the artifact status; the stored view is re-labelled with it. */
    fun routeRun(planId: UUID, runId: UUID): RouteRun = query(c, """SELECT r.payload,r.error_code,r.missing_retailer_ids,r.created_at,a.status,a.input_version
        FROM shopping_routes r JOIN shopping_artifacts a ON a.id=r.id WHERE r.id=? AND r.plan_id=? AND r.owner_id=?""", runId, planId, owner).use { s ->
        s.executeQuery().use { r ->
            if (!r.next()) throw ApiFailure(404, "RESOURCE_NOT_FOUND")
            val status = r.getString("status"); val created = r.instant("created_at")
            val view = r.getString("payload")?.let { shoppingJson.decodeFromString<RouteView>(it).copy(status = status) }
            val code = r.getString("error_code")
            val runStatus = when { status == "INVALIDATED" -> "INVALIDATED"; view == null -> "FAILED"; else -> "SUCCEEDED" }
            val error = code?.let(::routeError)
            RouteRun(runId.toString(), resource_id = planId.toString(), status = runStatus, input_version = r.getInt("input_version"),
                result = view.takeIf { runStatus == "SUCCEEDED" }, error = error,
                missing_retailer_ids = shoppingJson.decodeFromString(r.getString("missing_retailer_ids")),
                created_at = created.toString(), expires_at = created.plusSeconds(86400).toString())
        }
    }
    internal fun sessionRoute(sessionId: UUID): RouteView? = query(c, """SELECT r.payload,a.status FROM shopping_sessions s JOIN shopping_routes r ON r.id=s.route_id
        JOIN shopping_artifacts a ON a.id=r.id WHERE s.id=? AND s.owner_id=?""", sessionId, owner).use { s -> s.executeQuery().use { r ->
        if (r.next()) shoppingJson.decodeFromString<RouteView>(r.getString(1)).copy(status = r.getString(2)) else null
    } }
    private fun proposalColumn(column: String, sessionId: UUID, id: UUID): String? =
        query(c, "SELECT $column FROM shopping_item_proposals WHERE id=? AND session_id=?", id, sessionRow(sessionId).id).use { s -> s.executeQuery().use { r ->
            if (r.next()) r.getString(1) else throw ApiFailure(404, "RESOURCE_NOT_FOUND")
        } }
    /** API-SESSION-05. An expired or outdated proposal can still be read, never confirmed. */
    fun itemProposal(sessionId: UUID, id: UUID): ItemChangeProposal = shoppingJson.decodeFromString(proposalColumn("payload", sessionId, id)!!)
    /** API-ROUTE-05. A Session has one proposal at most, so its route proposal is found through the Session. */
    fun routeProposal(sessionId: UUID, id: UUID): RouteUpdateProposal =
        query(c, "SELECT route_proposal FROM shopping_item_proposals WHERE session_id=? AND route_proposal->>'id'=?", sessionRow(sessionId).id, id.toString()).use { s ->
            s.executeQuery().use { r -> if (r.next()) shoppingJson.decodeFromString(r.getString(1)) else throw ApiFailure(404, "RESOURCE_NOT_FOUND") }
        }
    internal fun openVersion(s: SessionRow, expected: Int): SessionRow {
        if (s.status != "IN_PROGRESS") throw ApiFailure(409, "INVALID_STATE", details = buildJsonObject { put("history_id", historyId(s.id)) })
        if (s.version != expected) throw ApiFailure(409, "VERSION_CONFLICT", details = buildJsonObject { put("current_version", s.version) })
        return s
    }
    protected fun liveProposal(sessionId: UUID, id: UUID, version: Int): ItemChangeProposal = itemProposal(sessionId, id).also {
        if (it.input_version != version || !clock.instant().isBefore(Instant.parse(it.expires_at))) throw ApiFailure(409, "PROPOSAL_EXPIRED")
    }
    internal data class ChangeTargets(val before: List<com.toked.smartshopping.backend.map.StopTarget>, val after: List<com.toked.smartshopping.backend.map.StopTarget>, val added: String)
    /** API-ROUTE-04 input: the current stops that still have something to buy, without and with the proposed item (BR-54B). */
    internal fun changeTargets(sessionId: UUID, expected: Int, proposalId: UUID): ChangeTargets {
        val s = openVersion(sessionRow(sessionId), expected)
        val proposal = liveProposal(sessionId, proposalId, s.version)
        val added = proposal.retailer_id ?: proposal.store_id
        val route = sessionRoute(sessionId)
        if (!proposal.route_recalculation_required || added == null || route == null) throw ApiFailure(409, "INVALID_STATE")
        val pending = sessionItems(sessionId).filter { it.status == ItemOutcome.PENDING }
        fun stops(items: List<SessionItemSnapshot>) = items.map { it.retailer_id ?: it.store_id }.toSet().let { open -> route.stops.filter { it.place in open } }.map {
            com.toked.smartshopping.backend.map.StopTarget(it.place, it.name, com.toked.smartshopping.backend.map.StopCandidate(it.place, it.store_id, it.name, it.address, it.location, it.source))
        }
        val branch = selections(s.planId).firstOrNull { it.retailer_id == added }?.store_id?.let(::store)
        val target = if (proposal.retailer_id == null) privateTarget(added) else com.toked.smartshopping.backend.map.StopTarget(added, retailerName(added), branch?.location?.let {
            com.toked.smartshopping.backend.map.StopCandidate(added, branch.id, branch.name, branch.address, it, "PLAN_STORE") })
        return ChangeTargets(stops(pending), stops(pending.filter { it.id != proposal.item_id }) + target, added)
    }
    internal fun storedStores(bbox: String?, q: String?, retailers: String?, limit: Int, cursor: String?): StoredMapPage {
        pageLimit(limit); searchQuery(q)
        // Without bbox the list is not geographic: it also returns branches that have no coordinates yet.
        val coordinates = bbox?.split(',')?.map { it.toDoubleOrNull() ?: invalid("bbox", "INVALID_BBOX") }
        if (coordinates != null) {
            if (coordinates.size != 4 || coordinates.any { !it.isFinite() }) invalid("bbox", "INVALID_BBOX")
            val (west, south, east, north) = coordinates
            if (west !in -180.0..180.0 || east !in -180.0..180.0 || south !in -90.0..90.0 || north !in -90.0..90.0 || west >= east || south >= north)
                invalid("bbox", "INVALID_BBOX")
        }
        val (west, south, east, north) = coordinates ?: listOf(null, null, null, null)
        val retailerIds = retailers?.split(',') ?: emptyList()
        if (retailerIds.size > 3 || retailerIds.any { it.isBlank() } || retailerIds.distinct().size != retailerIds.size) invalid("retailer_ids", "INVALID_SELECTION")
        val token = ShoppingCursor(listOf(owner.toString(), "stores", bbox, q, retailers), cursor)
        // The non-geographic list feeds the Plan form; hundreds of map-only branches would bury the chain's own list there.
        val rows = query(c, """SELECT payload,owner_id FROM shopping_stores WHERE deleted_at IS NULL AND (visibility='PUBLIC' OR owner_id=?)
            AND (?::numeric IS NOT NULL OR NOT starts_with(id,'$OSM_STORE'))
            AND (?::numeric IS NULL OR (payload->'location'->>'longitude')::numeric BETWEEN ? AND ?)
            AND (?::numeric IS NULL OR (payload->'location'->>'latitude')::numeric BETWEEN ? AND ?)
            AND (?::text IS NULL OR position(lower(?) in lower(coalesce(payload->>'name','')||' '||coalesce(payload->>'address','')))>0)
            AND (cardinality(?::text[])=0 OR retailer_id=ANY(?::text[])) AND (?::text IS NULL OR id>?) ORDER BY id LIMIT ?""",
            owner, west, west, west, east, south, south, north, q, q, c.createArrayOf("text", retailerIds.toTypedArray()),
            c.createArrayOf("text", retailerIds.toTypedArray()), token.after, token.after, limit + 1).use { s -> s.executeQuery().use { r -> buildList {
                while (r.next()) add(shoppingJson.decodeFromString<StoreSnapshot>(r.getString(1)).copy(can_edit = r.getObject("owner_id") == owner))
            } } }
        val items = rows.take(limit)
        val attribution = if (items.any { it.source in setOf("OSM", "PROVIDER") })
            listOf(StoreAttribution("© OpenStreetMap contributors", "https://www.openstreetmap.org/copyright")) else emptyList()
        val result = StoredMapResult(items, if (items.isEmpty()) "EMPTY" else "PARTIAL", attribution,
            listOf(ShoppingWarning("PLACES_NOT_CONNECTED", "Chỉ hiển thị cửa hàng đã có dữ liệu, chưa tìm thêm chi nhánh trên bản đồ.")))
        return StoredMapPage(result, if (rows.size > limit) token.next(items.last().id) else null)
    }
    internal data class ReviewState(val review: FinalizationReview, val refreshed: Map<String, Offer>)
    /** Re-checks each catalog item against the current offer; nothing is written here. */
    internal fun reviewState(id: UUID, now: Instant): ReviewState {
        val p = row(id)
        val records = records(id, p.currency)
        if (records.isEmpty()) throw ApiFailure(422, "EMPTY_LIST")
        if (p.status !in setOf(PlanStatus.BUILDING_LIST, PlanStatus.COMPARING, PlanStatus.OPTIMIZING)) throw ApiFailure(409, "INVALID_STATE")
        val refreshed = mutableMapOf<String, Offer>(); val changed = mutableListOf<String>()
        val unavailable = mutableListOf<String>(); val stale = mutableListOf<String>()
        val items = records.map { record ->
            val item = record.item; val snapshot = item.selected_price_snapshot
            if (snapshot == null) return@map item
            val current = if (snapshot.ref.kind == OfferKind.CATALOG) catalogOffer(snapshot.ref.id) else privateOffer(snapshot.ref.id, item.unit)
            val effective = when {
                current == null -> { unavailable += item.id; snapshot }
                current.version == snapshot.version || current.currency != p.currency -> snapshot
                // A newer observation replaces the snapshot; only a different price needs the User's confirmation.
                else -> current.copy(product = snapshot.product).also { refreshed[item.id] = it
                    val samePrice = it.price?.toBigDecimal()?.let { a -> snapshot.price?.toBigDecimal()?.compareTo(a) == 0 } ?: (snapshot.price == null)
                    if (!samePrice) changed += item.id }
            }
            val observed = effective.observed_at?.let { try { Instant.parse(it) } catch (_: java.time.format.DateTimeParseException) { null } }
            if (effective.price != null && (observed == null || observed < now.minusSeconds(86400))) stale += item.id
            if (effective === snapshot) item else item.copy(selected_price_snapshot = effective, subtotal = money.subtotal(effective.price, item.quantity, p.currency))
        }
        // A branch's own price and its chain's price are bought at the same place.
        val storeCount = selections(id).let { places -> items.mapNotNull { it.selected_price_snapshot?.let(places::placeOf) } }.distinct().size
        val summary = money.summary(p.budget, p.currency, items.map { it.id to it.subtotal })
        val warnings = summary.warnings + listOfNotNull(
            ShoppingWarning("PRICE_CHANGED", "Giá của một số món đã thay đổi kể từ khi thêm vào danh sách.", changed).takeIf { changed.isNotEmpty() },
            ShoppingWarning("PRICE_STALE", "Giá của một số món được ghi nhận hơn 24 giờ trước; giá tại cửa hàng có thể khác.", stale).takeIf { stale.isNotEmpty() },
            ShoppingWarning("OFFER_UNAVAILABLE", "Một số món không còn trong dữ liệu của nơi mua; giữ giá đã lưu khi thêm.", unavailable).takeIf { unavailable.isNotEmpty() },
            ShoppingWarning("STORE_LIMIT_EXCEEDED", "Danh sách dùng $storeCount nơi mua, vượt giới hạn ${p.maxStores}.").takeIf { storeCount > p.maxStores },
        )
        val base = plan(id)
        val view = base.copy(plan = base.plan.copy(budget_summary = summary), items = items, warnings = warnings)
        val reviewId = Security().digest("${p.id}|${p.version}|" + shoppingJson.encodeToString(items))
        return ReviewState(FinalizationReview(reviewId, p.version, view, changed, storeCount, storeCount <= p.maxStores), refreshed)
    }
    private fun catalogOffer(offerId: String): Offer? = query(c, """SELECT o.payload FROM shopping_offers o JOIN catalog_entries e ON e.kind=o.kind AND e.offer_id=o.id
        WHERE o.kind='CATALOG' AND o.id=? AND e.active""", offerId).use { s -> s.executeQuery().use { r ->
        if (r.next()) shoppingJson.decodeFromString<Offer>(r.getString(1)) else null
    } }
    /** Only while the product is still sold in the unit the item was added with; hidden, deleted or re-unit products count as gone. */
    private fun privateOffer(offerId: String, unit: String): Offer? = query(c, """SELECT o.payload,p.payload->>'unit' AS product_unit,sp.unit,sp.package_size FROM shopping_offers o JOIN shopping_store_products sp ON sp.id=o.store_product_id
        JOIN shopping_stores s ON s.id=sp.store_id LEFT JOIN shopping_products p ON p.id=sp.product_id
        WHERE o.kind='PRIVATE' AND o.id=? AND s.owner_id=? AND sp.status='ACTIVE'""", offerId, owner).use { s -> s.executeQuery().use { r ->
        if (r.next() && (r.getString("product_unit") ?: saleUnit(r.getString("unit"), r.getBigDecimal("package_size"))) == unit) shoppingJson.decodeFromString<Offer>(r.getString("payload")) else null
    } }
    /** The price of a private product is for its whole package, so a 5 kg bag must not read as a price "/ kg". */
    private fun saleUnit(unit: String, size: java.math.BigDecimal?) =
        if (size == null || size.compareTo(java.math.BigDecimal.ONE) == 0) unit else "gói ${size.stripTrailingZeros().toPlainString()} $unit"
    fun revision(id: UUID, revision: Int): RevisionSnapshot {
        row(id)
        return query(c, "SELECT payload FROM shopping_plan_revisions WHERE plan_id=? AND revision=?", id, revision).use { s -> s.executeQuery().use { r ->
            if (!r.next()) throw ApiFailure(404, "RESOURCE_NOT_FOUND")
            shoppingJson.decodeFromString(r.getString(1))
        } }
    }
    internal fun store(id: String): StoreSnapshot = query(c, "SELECT payload,owner_id FROM shopping_stores WHERE id=? AND deleted_at IS NULL AND (visibility='PUBLIC' OR owner_id=?)", id, owner).use { s ->
        s.executeQuery().use { r ->
            if (!r.next()) throw ApiFailure(404, "RESOURCE_NOT_FOUND")
            shoppingJson.decodeFromString<StoreSnapshot>(r.getString(1)).copy(can_edit = r.getObject("owner_id") == owner)
        }
    }
    /** API-STORE-04 for the owner's own Store. Hidden (INACTIVE) products are listed too, so the owner can bring them back. */
    internal fun privateCatalog(store: StoreSnapshot, category: String?, q: String?, limit: Int, cursor: String?): StoreCatalog {
        pageLimit(limit); searchQuery(q)
        val token = ShoppingCursor(listOf(owner.toString(), "store-products", store.id, store.version.toString(), category, q), cursor)
        val rows = privateProducts(store, category, q, null, token.after, limit + 1)
        return StoreCatalog(store, rows.take(limit), if (rows.size > limit) token.next(rows[limit - 1].id) else null,
            if (rows.isEmpty()) CatalogStatus.EMPTY else CatalogStatus.READY, emptyList())
    }
    protected fun privateProducts(store: StoreSnapshot, category: String?, q: String?, id: String?, after: String?, limit: Int): List<StoreProduct> =
        query(c, """SELECT sp.*,p.payload AS product_payload,o.payload AS offer_payload FROM shopping_store_products sp
            LEFT JOIN shopping_products p ON p.id=sp.product_id LEFT JOIN shopping_offers o ON o.kind='PRIVATE' AND o.store_id=sp.store_id AND o.store_product_id=sp.id
            WHERE sp.store_id=? AND (?::text IS NULL OR sp.category_id=?) AND (?::text IS NULL OR position((SELECT shopping_search_text(?)) in shopping_search_text(coalesce(sp.custom_name,p.payload->>'name','')))>0)
            AND (?::text IS NULL OR sp.id=?) AND (?::text IS NULL OR sp.id>?) ORDER BY sp.id LIMIT ?""", store.id, category, category, q, q, id, id, after, after, limit).use { s ->
            s.executeQuery().use { r -> buildList { while (r.next()) {
                val product = r.getString("product_payload")?.let { shoppingJson.decodeFromString<Product>(it) }
                add(StoreProduct(r.getString("id"), store.id, r.getString("product_id"), r.getString("custom_name"), product?.name ?: r.getString("custom_name"), r.getString("category_id"),
                    r.getBigDecimal("package_size")?.stripTrailingZeros()?.toPlainString(), r.getString("unit"), r.getString("status"),
                    r.getString("offer_payload")?.let { shoppingJson.decodeFromString<Offer>(it).copy(product = product).expireAt(clock.instant()) }, store.version))
            } } }
        }
    internal fun selected(ref: OfferRef): SelectedOffer {
        return query(c, """SELECT o.*,p.payload AS product_payload,sp.custom_name AS private_name,sp.unit AS private_unit,
            sp.package_size AS private_size,sp.quantity_step AS private_step,sp.category_id AS private_category,sp.product_id AS private_product,sp.status AS private_status
            FROM shopping_offers o LEFT JOIN shopping_products p ON p.id=o.product_id
            LEFT JOIN shopping_store_products sp ON sp.id=o.store_product_id AND sp.store_id=o.store_id
            WHERE o.kind=? AND o.id=? FOR SHARE OF o""", ref.kind.name, ref.id).use { s -> s.executeQuery().use { r ->
            if (!r.next()) throw ApiFailure(404, "RESOURCE_NOT_FOUND")
            val product = r.getString("product_payload")?.let { shoppingJson.decodeFromString<Product>(it) }
            val offer = shoppingJson.decodeFromString<Offer>(r.getString("payload")).copy(product = product).expireAt(clock.instant())
            val store = offer.store_id?.let(::store)
            when (ref.kind) {
                OfferKind.CATALOG -> {
                    if (store != null && (store.visibility != "PUBLIC" || store.retailer_id != offer.retailer_id)) invalid("offer_ref", "INVALID_STORE_RELATION")
                    if (product == null) invalid("offer_ref", "PRODUCT_REQUIRED")
                }
                OfferKind.PRIVATE -> {
                    if (store?.visibility != "PRIVATE" || !store.can_edit) throw ApiFailure(404, "RESOURCE_NOT_FOUND")
                    if (r.getString("private_product") != product?.id) invalid("offer_ref", "INVALID_STORE_PRODUCT")
                    if (r.getString("private_status") != "ACTIVE") throw ApiFailure(409, "OFFER_UNAVAILABLE")
                }
            }
            SelectedOffer(offer, product, store, r.getString("private_name"), product?.unit ?: saleUnit(r.getString("private_unit"), r.getBigDecimal("private_size")),
                product?.quantity_step ?: r.getBigDecimal("private_step").toPlainString(), product?.category_id ?: r.getString("private_category"))
        } }
    }
}
