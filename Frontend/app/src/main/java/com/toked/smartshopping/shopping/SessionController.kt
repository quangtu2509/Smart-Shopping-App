package com.toked.smartshopping.shopping

import com.toked.smartshopping.auth.AuthFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** "Lưu thành mẫu" dialog. `key` changes with the name so a retry of the same name stays idempotent. */
data class TemplateDraft(val name: String, val planId: String? = null, val historyId: String? = null, val key: String = UUID.randomUUID().toString(),
    val saving: Boolean = false, val saved: Boolean = false, val error: String? = null)
/** SESSION-03: pick an offer, confirm its quantity, then review the new route when the place is not on the current one. */
data class ItemChange(val replaces: SessionItem? = null, val offer: Offer? = null, val quantity: Quantity = Quantity.parse("1"),
    val proposal: ItemProposal? = null, val locating: Boolean = false, val route: RouteProposal? = null,
    /** Added product that is already waiting: `quantity` is then the new total. Session snapshots never change, so it is sent as a replacement. */
    val merges: SessionItem? = null) {
    val old get() = replaces ?: merges
}
data class SessionUiState(
    /** Full-screen flow: checklist while `session` is set, the completed History while `history` is set. */
    val open: Boolean = false, val session: ShoppingSession? = null, val history: ShoppingHistory? = null,
    val busy: Boolean = false, val confirmComplete: Boolean = false, val error: String? = null,
    /** Item whose ✕ was tapped: remove it or look for a replacement; closing the question changes nothing. */
    val askRemove: SessionItem? = null, val change: ItemChange? = null,
    val histories: List<ShoppingHistory> = emptyList(), val historyCursor: String? = null,
    val templates: List<ShoppingTemplate> = emptyList(), val templateCursor: String? = null,
    val loading: Boolean = false, val loadError: String? = null,
    val template: TemplateDraft? = null, val confirmDelete: ShoppingTemplate? = null,
)
sealed interface SessionAction {
    data class Outcome(val itemId: String, val status: String) : SessionAction
    data class AskRemove(val itemId: String) : SessionAction
    data object CancelRemove : SessionAction
    /** Opens the product picker; null adds a new item. */
    data class StartChange(val replacesId: String? = null) : SessionAction
    data class ChangeQuantity(val steps: Int) : SessionAction
    data object SubmitChange : SessionAction
    data class Located(val point: GeoPoint?) : SessionAction
    data object AcceptRoute : SessionAction
    /** One level back: the open question first, then the picker. */
    data object CancelChange : SessionAction
    data object AskComplete : SessionAction
    data object ConfirmComplete : SessionAction
    data object CancelComplete : SessionAction
    data object Retry : SessionAction
    data object Close : SessionAction
    data object Reload : SessionAction
    data object MoreHistories : SessionAction
    data object MoreTemplates : SessionAction
    data class OpenHistory(val id: String) : SessionAction
    data class AskTemplate(val planId: String? = null, val historyId: String? = null) : SessionAction
    data class TemplateName(val value: String) : SessionAction
    data object SaveTemplate : SessionAction
    data object CancelTemplate : SessionAction
    data class DeleteTemplate(val id: String) : SessionAction
    data object ConfirmDelete : SessionAction
    data object CancelDelete : SessionAction
}

/**
 * Start shopping → checklist → complete → History → Template. Owned by PlanController; every total shown is a server value.
 * A route is optional: the checklist works the same with or without one (SESSION-01 does not depend on ROUTE-01).
 */
class SessionController(private val gateway: PlanGateway, private val scope: CoroutineScope,
    private val onClosed: () -> Unit, private val onSessionEnded: () -> Unit) {
    private val mutable = MutableStateFlow(SessionUiState())
    val state = mutable.asStateFlow()
    /** The Plan's catalog while shopping; a chosen offer comes back here instead of going into the finalized list. */
    val picker = CatalogController(gateway, scope, {}, { clear(); onSessionEnded() }) { offer ->
        mutable.update { s ->
            val step = offer.product?.quantityStep ?: Quantity.parse("1")
            val merges = if (s.change?.replaces != null) null else s.session?.items?.firstOrNull { it.status == "PENDING" && it.productId != null && it.productId == offer.product?.id }
            s.copy(error = null, change = s.change?.copy(offer = offer, merges = merges, proposal = null, route = null, quantity = merges?.let { Quantity.parse((it.quantity.decimal() + step.decimal()).toPlainString()) }
                ?: s.change.replaces?.takeIf { it.unit == offer.product?.unit && fits(it.quantity, offer) }?.quantity ?: step))
        }
    }
    private var job: Job? = null
    private var homeJob: Job? = null
    private var templateJob: Job? = null
    /** Kept for Retry so an unconfirmed start is resent with the same key. */
    private var start: Pair<String, PlanMutation>? = null

    fun clear() { job?.cancel(); homeJob?.cancel(); templateJob?.cancel(); picker.clear(); start = null; mutable.value = SessionUiState() }
    /** Leaves the full-screen flow; the Home lists stay. */
    fun close() {
        job?.cancel(); picker.clear(); start = null
        mutable.update { it.copy(open = false, session = null, history = null, busy = false, confirmComplete = false, error = null, askRemove = null, change = null) }
    }
    /** `routeId` is a READY route from ROUTE-01; without it the checklist starts with no route. */
    fun start(view: ShoppingPlanView, routeId: String? = null) {
        val revision = view.currentFinalizedRevision ?: return
        if (state.value.busy) return
        val body = JSONObject().put("expected_version", view.plan.version).put("plan_revision", revision)
            .apply { if (routeId != null) put("route_id", routeId) }.toString()
        start = view.plan.id to PlanMutation(UUID.randomUUID().toString(), body, view.plan.id)
        mutable.update { it.copy(open = true, session = null, history = null) }
        sendStart()
    }
    private fun sendStart() {
        val (planId, mutation) = start ?: return
        work { gateway.startSession(planId, mutation).also { session -> mutable.update { it.copy(busy = false, session = session) } } }
    }
    fun onAction(action: SessionAction) {
        when (action) {
            is SessionAction.Outcome -> { mutable.update { it.copy(askRemove = null) }; outcome(action.itemId, action.status) }
            is SessionAction.AskRemove -> if (!state.value.busy) mutable.update { s -> s.copy(askRemove = s.session?.items?.firstOrNull { it.id == action.itemId && it.status == "PENDING" }) }
            SessionAction.CancelRemove -> mutable.update { it.copy(askRemove = null) }
            is SessionAction.StartChange -> startChange(action.replacesId)
            is SessionAction.ChangeQuantity -> mutable.update { s -> s.copy(change = s.change?.takeIf { !s.busy && it.offer != null }?.let { c ->
                val next = c.quantity.decimal() + (c.offer?.product?.quantityStep?.decimal() ?: java.math.BigDecimal.ONE) * action.steps.toBigDecimal()
                if (next.signum() > 0) c.copy(quantity = Quantity.parse(next.toPlainString()), proposal = null, route = null, locating = false) else c
            } ?: s.change) }
            SessionAction.SubmitChange -> submitChange()
            is SessionAction.Located -> proposeRoute(action.point)
            SessionAction.AcceptRoute -> state.value.change?.let { c -> if (c.proposal != null && c.route?.route != null) work { confirm(c.proposal, c.route.id) } }
            SessionAction.CancelChange -> if (!state.value.busy) {
                val back = state.value.change?.takeIf { it.offer != null }
                if (back == null) picker.clear()
                mutable.update { it.copy(error = null, change = back?.let { c -> ItemChange(c.replaces) }) }
            }
            SessionAction.AskComplete -> if (!state.value.busy && state.value.session != null) mutable.update { it.copy(confirmComplete = true) }
            SessionAction.CancelComplete -> mutable.update { it.copy(confirmComplete = false) }
            SessionAction.ConfirmComplete -> complete()
            SessionAction.Retry -> if (!state.value.busy && state.value.session == null) sendStart()
            // Leaving never loses data: the Session lives on the server and is resumed from the Plan.
            SessionAction.Close -> onClosed()
            SessionAction.Reload -> loadHome()
            SessionAction.MoreHistories -> loadHome(moreHistories = true)
            SessionAction.MoreTemplates -> loadHome(moreTemplates = true)
            is SessionAction.OpenHistory -> state.value.histories.firstOrNull { it.id == action.id }?.let { history ->
                mutable.update { it.copy(open = true, session = null, history = history, error = null) }
            }
            is SessionAction.AskTemplate -> if ((action.planId == null) != (action.historyId == null))
                mutable.update { it.copy(template = TemplateDraft("", action.planId, action.historyId)) }
            is SessionAction.TemplateName -> mutable.update { s -> s.copy(template = s.template?.takeIf { !it.saving && !it.saved }
                ?.copy(name = action.value.take(120), key = UUID.randomUUID().toString(), error = null) ?: s.template) }
            SessionAction.SaveTemplate -> saveTemplate()
            SessionAction.CancelTemplate -> if (state.value.template?.saving != true) mutable.update { it.copy(template = null) }
            is SessionAction.DeleteTemplate -> mutable.update { s -> s.copy(confirmDelete = s.templates.firstOrNull { it.id == action.id }) }
            SessionAction.CancelDelete -> mutable.update { it.copy(confirmDelete = null) }
            SessionAction.ConfirmDelete -> deleteTemplate()
        }
    }
    private fun work(block: suspend () -> Unit) {
        if (state.value.busy) return
        mutable.update { it.copy(busy = true, error = null) }
        job = scope.launch {
            try { block(); currentCoroutineContext().ensureActive() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { failed(failure) }
        }
    }
    private fun outcome(itemId: String, status: String) {
        val session = state.value.session ?: return
        val item = session.items.firstOrNull { it.id == itemId } ?: return
        // API-SESSION-03: every allowed move has PENDING on one side.
        if (status !in userOutcomes || item.status !in userOutcomes || item.status == status || (item.status != "PENDING" && status != "PENDING")) return
        val body = JSONObject().put("expected_version", session.version).put("status", status).toString()
        work { gateway.sessionOutcome(session.id, itemId, PlanMutation(UUID.randomUUID().toString(), body)).also { next -> mutable.update { it.copy(busy = false, session = next) } } }
    }
    private fun fits(quantity: Quantity, offer: Offer) = quantity.decimal().remainder(offer.product?.quantityStep?.decimal() ?: java.math.BigDecimal.ONE).signum() == 0
    private fun startChange(replacesId: String?) {
        val session = state.value.session ?: return
        val old = replacesId?.let { id -> session.items.firstOrNull { it.id == id && it.status == "PENDING" } ?: return }
        mutable.update { it.copy(askRemove = null) }
        work {
            val view = gateway.plan(session.planId); currentCoroutineContext().ensureActive()
            // UC-26: a replacement starts from the old item's category and place; the User can widen both.
            picker.open(view, CatalogFilter(retailer = old?.retailerId?.takeIf { id -> view.plan.selections.any { it.retailerId == id } },
                category = old?.categoryId?.takeIf { it in view.plan.categoryIds }))
            mutable.update { it.copy(busy = false, change = ItemChange(old)) }
        }
    }
    private fun submitChange() {
        val session = state.value.session ?: return; val change = state.value.change ?: return; val offer = change.offer ?: return
        if (change.locating) return
        work {
            // Resending an unconfirmed change reuses its proposal, so a lost answer never adds the item twice.
            val proposal = change.proposal ?: gateway.proposeItem(session.id, PlanMutation(UUID.randomUUID().toString(), JSONObject().put("expected_version", session.version)
                .put("kind", if (change.old == null) "ADD" else "REPLACE").apply { change.old?.let { put("item_id", it.id) } }
                .put("offer_ref", JSONObject().put("kind", offer.ref.kind).put("id", offer.ref.id)).put("expected_offer_version", offer.version)
                .put("quantity", change.quantity.value).toString()))
            currentCoroutineContext().ensureActive()
            mutable.update { it.copy(change = change.copy(proposal = proposal, route = null, locating = proposal.routeRequired)) }
            if (proposal.routeRequired) mutable.update { it.copy(busy = false) } else confirm(proposal, null)
        }
    }
    private fun proposeRoute(point: GeoPoint?) {
        val session = state.value.session ?: return; val change = state.value.change?.takeIf { it.locating } ?: return; val proposal = change.proposal ?: return
        mutable.update { it.copy(change = change.copy(locating = false),
            error = if (point == null) "Chưa lấy được vị trí hiện tại nên chưa tính được tuyến mới. Bật vị trí rồi thử lại, hoặc chọn món ở nơi đã có trong tuyến." else null) }
        if (point == null) return
        work {
            val route = gateway.proposeRoute(session.id, PlanMutation(UUID.randomUUID().toString(), JSONObject().put("expected_version", session.version)
                .put("item_change_proposal_id", proposal.id).put("start_location", JSONObject().put("latitude", point.latitude).put("longitude", point.longitude)).toString()))
            currentCoroutineContext().ensureActive()
            mutable.update { it.copy(busy = false, error = route.error, change = it.change?.copy(route = route)) }
        }
    }
    /** API-SESSION-06: item and route change together. The proposal ID is the key, so a retry replays the first answer. */
    private suspend fun confirm(proposal: ItemProposal, routeId: String?) {
        val session = state.value.session ?: return
        val body = JSONObject().put("expected_version", proposal.inputVersion).put("accept_route_change", routeId != null).apply { if (routeId != null) put("route_proposal_id", routeId) }
        val next = gateway.confirmItem(session.id, proposal.id, PlanMutation(proposal.id, body.toString())); currentCoroutineContext().ensureActive()
        picker.clear()
        mutable.update { it.copy(busy = false, session = next, change = null) }
    }
    private fun complete() {
        val session = state.value.session ?: return
        if (!state.value.confirmComplete) return
        // The User confirmed exactly the items still pending on screen; the server rejects any other set.
        val body = JSONObject().put("expected_version", session.version)
            .put("confirmed_skip_pending_ids", JSONArray(session.items.filter { it.status == "PENDING" }.map { it.id })).toString()
        mutable.update { it.copy(confirmComplete = false) }
        work {
            val history = gateway.completeSession(session.id, PlanMutation(UUID.randomUUID().toString(), body))
            mutable.update { it.copy(busy = false, session = null, history = history, histories = (listOf(history) + it.histories).distinctBy { h -> h.id }) }
        }
    }
    private suspend fun failed(failure: Exception) {
        if (failure is AuthFailure.SessionEnded) { clear(); onSessionEnded(); return }
        val code = (failure as? AuthFailure.Http)?.code
        mutable.update { it.copy(busy = false, change = when (code) {
            // The Session moved on: back to the reloaded checklist instead of resending an old consent.
            "VERSION_CONFLICT", "INVALID_STATE" -> null
            "PRICE_CHANGED", "OFFER_UNAVAILABLE" -> it.change?.let { c -> ItemChange(c.replaces) }
            "PROPOSAL_EXPIRED", "ROUTE_CONFIRMATION_REQUIRED" -> it.change?.copy(proposal = null, route = null)
            else -> it.change
        }, error = when {
            code == "PRICE_CHANGED" -> "Giá vừa thay đổi. Hãy chọn lại sản phẩm."
            code == "OFFER_UNAVAILABLE" -> "Sản phẩm hiện không còn hàng. Hãy chọn sản phẩm khác."
            code in setOf("PROPOSAL_EXPIRED", "ROUTE_CONFIRMATION_REQUIRED") -> "Đề xuất đã hết hạn. Hãy xác nhận lại món và số lượng."
            code in setOf("MAP_PROVIDER_UNCONFIGURED", "MAP_PROVIDER_UNAVAILABLE") -> "Chưa tính được tuyến mới. Danh sách và tuyến cũ vẫn giữ nguyên."
            code in setOf("VERSION_CONFLICT", "PENDING_ITEMS_REQUIRE_CONFIRMATION") -> "Danh sách vừa thay đổi ở nơi khác. Đã tải lại, hãy kiểm tra rồi thử lại."
            code == "INVALID_STATE" -> "Lần mua sắm này đã kết thúc hoặc kế hoạch không còn ở trạng thái đã chốt."
            failure is AuthFailure.Http -> "Chưa thực hiện được (${failure.status} ${failure.code})."
            else -> "Chưa thực hiện được. Kiểm tra kết nối và thử lại."
        }) }
        if (code in setOf("PRICE_CHANGED", "OFFER_UNAVAILABLE")) picker.onAction(CatalogAction.Reload)
        val id = state.value.session?.id ?: return
        if (code in setOf("VERSION_CONFLICT", "PENDING_ITEMS_REQUIRE_CONFIRMATION", "INVALID_STATE")) try {
            val current = gateway.session(id); currentCoroutineContext().ensureActive()
            mutable.update { it.copy(session = current) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { }
    }
    /** Histories and templates for Home; a "more" call appends that list's next page. */
    fun loadHome(moreHistories: Boolean = false, moreTemplates: Boolean = false) {
        if (homeJob?.isActive == true) return
        val s = state.value
        if ((moreHistories && s.historyCursor == null) || (moreTemplates && s.templateCursor == null)) return
        mutable.update { it.copy(loading = true, loadError = null) }
        homeJob = scope.launch {
            try {
                val histories = if (moreTemplates) null else gateway.histories(if (moreHistories) s.historyCursor else null)
                val templates = if (moreHistories) null else gateway.templates(if (moreTemplates) s.templateCursor else null)
                currentCoroutineContext().ensureActive()
                mutable.update { it.copy(loading = false,
                    histories = histories?.let { page -> ((if (moreHistories) it.histories else emptyList()) + page.items).distinctBy { h -> h.id } } ?: it.histories,
                    historyCursor = if (histories != null) histories.nextCursor else it.historyCursor,
                    templates = templates?.let { page -> ((if (moreTemplates) it.templates else emptyList()) + page.items).distinctBy { t -> t.id } } ?: it.templates,
                    templateCursor = if (templates != null) templates.nextCursor else it.templateCursor) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (failure is AuthFailure.SessionEnded) { clear(); onSessionEnded() }
                else mutable.update { it.copy(loading = false, loadError = "Chưa tải được lịch sử và mẫu. Kiểm tra kết nối và thử lại.") }
            }
        }
    }
    private fun saveTemplate() {
        val draft = state.value.template ?: return
        if (draft.saving || draft.saved) return
        val name = draft.name.trim()
        if (name.isEmpty()) { mutable.update { it.copy(template = draft.copy(error = "Nhập tên mẫu.")) }; return }
        val body = JSONObject().put("name", name).apply { if (draft.planId != null) put("source_plan_id", draft.planId) else put("source_history_id", draft.historyId) }.toString()
        mutable.update { it.copy(template = draft.copy(saving = true, error = null)) }
        templateJob = scope.launch {
            try {
                val saved = gateway.saveTemplate(PlanMutation(draft.key, body)); currentCoroutineContext().ensureActive()
                mutable.update { it.copy(template = draft.copy(name = saved.name, saved = true), templates = (listOf(saved) + it.templates).distinctBy { t -> t.id }) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (failure is AuthFailure.SessionEnded) { clear(); onSessionEnded(); return@launch }
                mutable.update { it.copy(template = draft.copy(error = when ((failure as? AuthFailure.Http)?.code) {
                    "EMPTY_LIST" -> "Không có món nào để lưu thành mẫu (lịch sử chỉ lưu các món đã mua)."
                    "VALIDATION_ERROR" -> "Tên mẫu chưa hợp lệ (tối đa 120 ký tự)."
                    null -> "Chưa xác nhận được kết quả lưu. Nhấn Lưu mẫu để gửi lại đúng yêu cầu cũ."
                    else -> "Chưa lưu được mẫu. Hãy thử lại."
                })) }
            }
        }
    }
    private fun deleteTemplate() {
        val template = state.value.confirmDelete ?: return
        if (templateJob?.isActive == true) return
        mutable.update { it.copy(confirmDelete = null, loadError = null) }
        templateJob = scope.launch {
            try {
                // 404: an earlier attempt already deleted it.
                try { gateway.deleteTemplate(template.id, template.version) } catch (gone: AuthFailure.Http) { if (gone.status != 404) throw gone }
                currentCoroutineContext().ensureActive()
                mutable.update { it.copy(templates = it.templates.filterNot { t -> t.id == template.id }) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (failure is AuthFailure.SessionEnded) { clear(); onSessionEnded() }
                else mutable.update { it.copy(loadError = "Chưa xóa được mẫu. Tải lại rồi thử lại.") }
            }
        }
    }
    private companion object { val userOutcomes = setOf("PENDING", "PURCHASED", "REMOVED_BY_USER") }
}
