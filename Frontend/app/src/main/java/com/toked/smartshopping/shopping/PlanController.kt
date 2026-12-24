package com.toked.smartshopping.shopping

import com.toked.smartshopping.auth.AuthFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

enum class PlanStep { CLOSED, BUDGET, STORES, CATEGORIES, DETAIL }
/** TEMPLATE-02 review: `chosen` maps template item -> offer id the User will accept; EQUIVALENT waits for a tap and MISSING is never chosen. */
data class ReuseState(val run: ReuseRun, val chosen: Map<String, String> = emptyMap(), val polling: Boolean = false,
    val accepting: Boolean = false, val error: String? = null)
data class PlanUiState(
    val catalogOpen: Boolean = false,
    /** Selected list / review / finalized flow, shown above the catalog when both are open. */
    val listOpen: Boolean = false,
    val step: PlanStep = PlanStep.CLOSED, val draft: PlanDraft = PlanDraft(), val saved: ShoppingPlanView? = null,
    val editing: Boolean = false, val maxStores: Int? = null, val retailers: List<PlanReference> = emptyList(),
    val categories: List<PlanReference> = emptyList(), val stores: Map<String, PlanStore> = emptyMap(), val retailerQuery: String = "",
    val referencesLoading: Boolean = false, val referenceError: String? = null,
    val saving: Boolean = false, val opening: Boolean = false, val pending: PlanMutation? = null, val retrySeconds: Int = 0,
    val errors: Map<String, String> = emptyMap(), val message: String? = null, val confirmExit: Boolean = false, val conflict: Boolean = false,
    val plans: List<ShoppingPlan> = emptyList(), val nextCursor: String? = null, val plansLoading: Boolean = false, val plansError: String? = null,
    /** Stores listed for picking (public branches + the owner's private stores), in server order. */
    val branches: List<PlanStore> = emptyList(),
    /** Plan awaiting delete confirmation on Home. */
    val confirmDelete: ShoppingPlan? = null,
    /** Set while creating a Plan from a template; saving then calls API-TEMPLATE-05 instead of POST /plans. */
    val template: ShoppingTemplate? = null,
    val reuse: ReuseState? = null,
) {
    val frozen: Boolean get() = saving || opening || pending != null
    /** Name of a chain, or of the User's own store (a place is a retailer id, else a store id). */
    fun placeNamed(id: String?): String? = retailers.firstOrNull { it.id == id }?.name ?: stores[id]?.name
    fun branchesOf(retailerId: String): List<PlanStore> = branches.filter { it.retailerId == retailerId }
}

sealed interface PlanAction {
    data object New : PlanAction
    data object Back : PlanAction
    data object Cancel : PlanAction
    data object Continue : PlanAction
    data object Save : PlanAction
    data class Budget(val value: String) : PlanAction
    data class Retailer(val id: String) : PlanAction
    data class RetailerQuery(val value: String) : PlanAction
    data class Category(val id: String) : PlanAction
    /** Shop the whole chain instead of specific branches. */
    data class Chain(val retailerId: String) : PlanAction
    data class Store(val id: String) : PlanAction
    data object RetryReferences : PlanAction
    data object ReloadPlans : PlanAction
    data object MorePlans : PlanAction
    data class Open(val id: String) : PlanAction
    data object Edit : PlanAction
    data object Browse : PlanAction
    data object ReloadConflict : PlanAction
    data object CancelConflict : PlanAction
    data object ConfirmExit : PlanAction
    data object CancelExit : PlanAction
    data object OpenList : PlanAction
    data object AddProducts : PlanAction
    data object Home : PlanAction
    data class Delete(val id: String) : PlanAction
    data object ConfirmDelete : PlanAction
    data object CancelDelete : PlanAction
    /** Finalized/in-progress Plan: start or resume its shopping Session. */
    data object StartShopping : PlanAction
    /** Finalized Plan: open the map to compute a route before starting (ROUTE-01). */
    data object OpenRoute : PlanAction
    data object SaveTemplate : PlanAction
    /** From the List: compare the basket at each place, or look for a better way to buy it. */
    data object CompareBaskets : PlanAction
    data object Optimize : PlanAction
    /** SUGGEST-01, from the catalog or the List. */
    data object Suggest : PlanAction
    data class Reuse(val template: ShoppingTemplate) : PlanAction
    data class ToggleMatch(val templateItemId: String) : PlanAction
    data class ChooseOffer(val templateItemId: String, val offerId: String) : PlanAction
    data object AcceptMatches : PlanAction
    data object RetryReuse : PlanAction
    data object SkipMatches : PlanAction
}

/** Screen state owned by RegisterViewModel's scope. No I/O starts during construction. */
class PlanController(private val gateway: PlanGateway, private val scope: CoroutineScope, private val onSessionEnded: () -> Unit) {
    private val mutable = MutableStateFlow(PlanUiState())
    val state = mutable.asStateFlow()
    val catalog = CatalogController(gateway,scope,{ view -> mutable.update { it.copy(saved=view,draft=PlanDraft.from(view.plan)) } },onSessionEnded)
    val list = ListController(gateway, scope, { view ->
        catalog.sync(view)
        // A finalized Plan no longer accepts catalog additions; leave the catalog underneath.
        if (view.plan.status !in editablePlans) catalog.close()
        mutable.update { it.copy(saved = view, draft = PlanDraft.from(view.plan), catalogOpen = it.catalogOpen && view.plan.status in editablePlans) }
    }, onSessionEnded)
    val session = SessionController(gateway, scope, { close() }, onSessionEnded)
    val route = RouteController(gateway, scope, { view, routeId -> session.start(view, routeId) }, onSessionEnded)
    val map = MapController(gateway, scope, onSessionEnded)
    val store = StoreController(gateway, scope, { saved ->
        map.saved(saved)
        mutable.update { it.copy(stores = it.stores + (saved.id to saved), branches = it.branches.map { b -> if (b.id == saved.id) saved else b }) }
    }, onSessionEnded, { gone ->
        // `stores` keeps the name for finished Plans that still mention it.
        map.removed(gone); mutable.update { it.copy(branches = it.branches.filterNot { b -> b.id == gone.id }) }
    })
    val optimize = OptimizeController(gateway, scope, { view, applied ->
        catalog.sync(view); list.open(view, applied)
        mutable.update { it.copy(saved = view, draft = PlanDraft.from(view.plan), listOpen = it.listOpen || applied != null) }
    }, onSessionEnded)
    private var referenceJob: Job? = null
    private var listJob: Job? = null
    private var formJob: Job? = null
    private var retryJob: Job? = null
    private var owner: String? = null

    fun clear() {
        catalog.clear(); list.clear(); session.clear(); route.clear(); map.clear(); store.clear(); optimize.clear()
        referenceJob?.cancel(); listJob?.cancel(); formJob?.cancel()
        retryJob?.cancel()
        referenceJob = null; listJob = null; formJob = null
        owner = null; mutable.value = PlanUiState()
    }
    fun home(ownerId: String, mode: String? = null) {
        if (owner != ownerId) { clear(); owner = ownerId }
        optimize.defaultMode = mode ?: "BALANCED"
        if (state.value.step == PlanStep.CLOSED) { loadPlans(); session.loadHome() }
    }
    fun onAction(action: PlanAction) {
        when (action) {
            PlanAction.New -> if (!state.value.saving) {
                mutable.update { PlanUiState(step = PlanStep.BUDGET, plans = it.plans, nextCursor = it.nextCursor) }
                loadReferences()
            }
            PlanAction.Back -> back()
            PlanAction.Cancel -> cancel()
            PlanAction.Continue -> next()
            PlanAction.Save -> save()
            is PlanAction.Budget -> edit { it.copy(budget = action.value.take(128)) }
            is PlanAction.Retailer -> selectRetailer(action.id)
            is PlanAction.RetailerQuery -> if (!state.value.frozen) mutable.update { it.copy(retailerQuery = action.value.take(200)) }
            is PlanAction.Category -> if (action.id in state.value.draft.categoryIds || state.value.categories.any { it.id == action.id && it.status == "ACTIVE" }) edit {
                it.copy(categoryIds = if (action.id in it.categoryIds) it.categoryIds - action.id else it.categoryIds + action.id)
            }
            is PlanAction.Chain -> if (state.value.retailers.any { it.id == action.retailerId && it.status == "ACTIVE" })
                choose { current -> current.filterNot { it.retailerId == action.retailerId } + Selection(action.retailerId, null) }
            is PlanAction.Store -> selectStore(action.id)
            PlanAction.RetryReferences -> loadReferences()
            PlanAction.ReloadPlans -> loadPlans()
            PlanAction.MorePlans -> loadPlans(more = true)
            is PlanAction.Open -> open(action.id)
            PlanAction.Edit -> editSaved()
            PlanAction.Browse -> browse()
            PlanAction.ReloadConflict -> state.value.saved?.plan?.id?.let { open(it) }
            PlanAction.CancelConflict -> mutable.update { it.copy(conflict = false) }
            PlanAction.ConfirmExit -> close()
            PlanAction.CancelExit -> mutable.update { it.copy(confirmExit = false) }
            PlanAction.OpenList -> state.value.saved?.let { view ->
                if (state.value.saving || state.value.opening) return
                list.open(view); mutable.update { it.copy(listOpen = true) }
            }
            PlanAction.AddProducts -> { list.close(); mutable.update { it.copy(listOpen = false) }; if (!state.value.catalogOpen) browse() }
            PlanAction.Home -> close()
            is PlanAction.Delete -> mutable.update { s -> s.copy(confirmDelete = s.plans.firstOrNull { it.id == action.id && it.deletable }) }
            PlanAction.CancelDelete -> mutable.update { it.copy(confirmDelete = null) }
            PlanAction.ConfirmDelete -> delete()
            PlanAction.StartShopping -> state.value.saved?.let { session.start(it) }
            PlanAction.OpenRoute -> state.value.saved?.takeIf { it.plan.status == PlanState.FINALIZED }?.let(route::open)
            PlanAction.CompareBaskets -> state.value.saved?.let { optimize.open(it, OptimizeScreen.BASKETS) }
            PlanAction.Optimize -> state.value.saved?.let { optimize.open(it, OptimizeScreen.OPTIONS) }
            PlanAction.Suggest -> state.value.saved?.let { optimize.open(it, OptimizeScreen.SUGGEST) }
            PlanAction.SaveTemplate -> state.value.saved?.let { session.onAction(SessionAction.AskTemplate(planId = it.plan.id)) }
            is PlanAction.Reuse -> if (!state.value.saving) {
                mutable.update { PlanUiState(step = PlanStep.BUDGET, plans = it.plans, nextCursor = it.nextCursor, template = action.template) }
                loadReferences()
            }
            is PlanAction.ToggleMatch -> reuseEdit { r -> val match = r.run.matches.firstOrNull { it.templateItemId == action.templateItemId && it.candidates.isNotEmpty() }
                if (match == null) r else r.copy(chosen = if (action.templateItemId in r.chosen) r.chosen - action.templateItemId
                    else r.chosen + (action.templateItemId to match.candidates.first().ref.id)) }
            is PlanAction.ChooseOffer -> reuseEdit { r -> if (r.run.matches.any { m -> m.templateItemId == action.templateItemId && m.candidates.any { it.ref.id == action.offerId } })
                r.copy(chosen = r.chosen + (action.templateItemId to action.offerId)) else r }
            PlanAction.AcceptMatches -> acceptMatches()
            PlanAction.RetryReuse -> state.value.reuse?.takeIf { !it.polling && !it.accepting }?.let { formJob?.cancel(); formJob = scope.launch { poll(it.run.copy(status = "RUNNING")) } }
            PlanAction.SkipMatches -> if (state.value.reuse?.accepting != true) { formJob?.cancel(); mutable.update { it.copy(reuse = null, template = null) }; browse() }
        }
    }
    private fun edit(change: (PlanDraft) -> PlanDraft) {
        if (state.value.frozen) return
        mutable.update { it.copy(draft = change(it.draft), errors = emptyMap(), message = null) }
    }
    private fun selectRetailer(id: String) {
        if (state.value.draft.selections.none { it.retailerId == id } && state.value.retailers.none { it.id == id && it.status == "ACTIVE" }) return
        choose { current -> if (current.any { it.retailerId == id }) current.filterNot { it.retailerId == id } else current + Selection(id, null) }
    }
    private fun selectStore(id: String) {
        val store = state.value.stores[id] ?: return
        choose { current -> if (current.any { it.storeId == id }) current.filterNot { it.storeId == id }
            else current.filterNot { it.storeId == null && it.retailerId != null && it.retailerId == store.retailerId } + Selection(store.retailerId, id) }
    }
    private fun choose(change: (List<Selection>) -> List<Selection>) {
        if (state.value.frozen) return
        val choices = change(state.value.draft.selections)
        val limit = state.value.maxStores
        if (limit == null || choices.size > limit) {
            mutable.update { it.copy(errors = it.errors + ("selections" to if (limit == null) limitMissing(it) else "Chỉ chọn tối đa $limit nơi mua. Bỏ bớt một lựa chọn trước.")) }
        } else edit { it.copy(selections = choices) }
    }
    /** The store limit arrives with the references; while they load, say so instead of reporting a failure. */
    private fun limitMissing(s: PlanUiState) = if (s.referencesLoading) "Đang tải danh sách nơi mua. Chờ một chút rồi thử lại." else "Chưa tải được giới hạn cửa hàng. Hãy thử lại."
    private fun draftErrors(s: PlanUiState) = s.draft.errors(s.maxStores).let { e -> if (s.maxStores == null) e + ("selections" to limitMissing(s)) else e }
    private fun back() {
        val s = state.value
        if (s.listOpen) { if (!list.back()) { list.close(); mutable.update { it.copy(listOpen = false) } }; return }
        if (s.catalogOpen) { catalog.close();mutable.update { it.copy(catalogOpen=false) };return }
        if (s.saving || s.opening) return
        if (s.pending != null || s.step == PlanStep.BUDGET) { cancel(); return }
        when (s.step) {
            PlanStep.STORES -> mutable.update { it.copy(step = PlanStep.BUDGET, errors = emptyMap(), message = null) }
            PlanStep.CATEGORIES -> mutable.update { it.copy(step = PlanStep.STORES, errors = emptyMap(), message = null) }
            PlanStep.DETAIL -> close()
            PlanStep.BUDGET, PlanStep.CLOSED -> Unit
        }
    }
    /** Leaves the form from any step; unsaved input or an unconfirmed save asks first. */
    private fun cancel() {
        val s = state.value
        if (s.saving || s.opening) return
        val unchanged = if (s.editing) s.saved?.plan?.let { s.draft == PlanDraft.from(it) } == true else s.draft == PlanDraft()
        if (s.pending == null && unchanged) close() else mutable.update { it.copy(confirmExit = true) }
    }
    private fun close() {
        if (state.value.saving) return
        catalog.close(); list.close(); session.close()
        referenceJob?.cancel(); formJob?.cancel(); retryJob?.cancel()
        mutable.update { PlanUiState(plans = it.plans, nextCursor = it.nextCursor, retailers = it.retailers, categories = it.categories) }
        loadPlans(); session.loadHome()
    }
    private fun next() {
        val s = state.value
        if (s.frozen) return
        val errors = draftErrors(s)
        val field = when (s.step) { PlanStep.BUDGET -> "budget"; PlanStep.STORES -> "selections"; PlanStep.CATEGORIES, PlanStep.CLOSED, PlanStep.DETAIL -> null }
        if (field != null && errors[field] != null) { mutable.update { it.copy(errors = mapOf(field to errors.getValue(field))) }; return }
        when (s.step) {
            PlanStep.BUDGET -> mutable.update { it.copy(step = PlanStep.STORES, errors = emptyMap()) }
            PlanStep.STORES -> mutable.update { it.copy(step = PlanStep.CATEGORIES, errors = emptyMap()) }
            PlanStep.CATEGORIES -> save()
            PlanStep.CLOSED, PlanStep.DETAIL -> Unit
        }
    }
    private fun loadReferences() {
        if (referenceJob?.isActive == true) return
        mutable.update { it.copy(referencesLoading = true, referenceError = null) }
        referenceJob = scope.launch {
            try {
                val limit = gateway.planMaxStores().also { require(it in 1..3) }
                // Names show as soon as they arrive: every screen labels its prices with them, and branches take longest.
                val retailers = gateway.allReferences("retailers"); currentCoroutineContext().ensureActive()
                mutable.update { it.copy(retailers = retailers, maxStores = if (it.editing || it.step == PlanStep.DETAIL) it.saved?.plan?.maxStores ?: limit else limit) }
                val categories = gateway.allReferences("categories"); currentCoroutineContext().ensureActive()
                mutable.update { it.copy(categories = categories) }
                val branches = mutableListOf<PlanStore>(); val seen = mutableSetOf<String>()
                var cursor: String? = null
                do {
                    val page = gateway.planStores(null, "", cursor)
                    branches += page.items
                    cursor = page.nextCursor
                    if (cursor != null && !seen.add(cursor)) throw AuthFailure.InvalidResponse()
                } while (cursor != null)
                currentCoroutineContext().ensureActive()
                val stores = branches.distinctBy { it.id }
                mutable.update { it.copy(referencesLoading = false, branches = stores, stores = it.stores + stores.associateBy { b -> b.id }) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (!ended(failure)) mutable.update { it.copy(referencesLoading = false, referenceError = "Chưa tải được nơi mua hoặc nhóm hàng. Kiểm tra kết nối và thử lại.") } }
        }
    }
    private fun loadPlans(more: Boolean = false) {
        if (listJob?.isActive == true) return
        val cursor = if (more) state.value.nextCursor ?: return else null
        mutable.update { it.copy(plansLoading = true, plansError = null) }
        listJob = scope.launch {
            try {
                val page = gateway.plans(cursor)
                currentCoroutineContext().ensureActive()
                mutable.update { it.copy(plansLoading = false, plans = ((if (more) it.plans else emptyList()) + page.items).distinctBy { p -> p.id }, nextCursor = page.nextCursor) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (!ended(failure)) mutable.update { it.copy(plansLoading = false, plansError = "Chưa tải được kế hoạch đã lưu.") } }
        }
    }
    private fun delete() {
        val plan = state.value.confirmDelete ?: return
        listJob?.cancel()
        mutable.update { it.copy(confirmDelete = null, plansLoading = true, plansError = null) }
        listJob = scope.launch {
            try {
                // 404: an earlier attempt already deleted it (a retried DELETE cannot replay a missing Plan).
                try { gateway.deletePlan(plan.id, plan.version) } catch (gone: AuthFailure.Http) { if (gone.status != 404) throw gone }
                currentCoroutineContext().ensureActive()
                mutable.update { it.copy(plansLoading = false, plans = it.plans.filterNot { p -> p.id == plan.id }) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (!ended(failure)) mutable.update { it.copy(plansLoading = false, plansError =
                if (failure is AuthFailure.Http && failure.status == 409) "Kế hoạch đã thay đổi hoặc đang mua dở nên chưa xóa được. Tải lại rồi thử lại."
                else "Chưa xóa được kế hoạch. Kiểm tra kết nối và thử lại.") } }
        }
    }
    private fun open(id: String) {
        if (state.value.saving || state.value.opening) return
        referenceJob?.cancel(); formJob?.cancel()
        mutable.update { it.copy(step = PlanStep.DETAIL, opening = true, message = null, saved = null, conflict = false, pending = null, editing = false) }
        formJob = scope.launch {
            try {
                val view = gateway.plan(id)
                val stores = view.plan.selections.mapNotNull { it.storeId }.associateWith { gateway.planStore(it) }
                currentCoroutineContext().ensureActive()
                mutable.update { it.copy(opening = false, saved = view, draft = PlanDraft.from(view.plan), maxStores = view.plan.maxStores, stores = it.stores + stores) }
                loadReferences()
                // A Plan being shopped opens straight on its checklist.
                if (view.plan.status == PlanState.IN_PROGRESS) session.start(view)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { if (!ended(failure)) mutable.update { it.copy(opening = false, message = "Chưa mở được kế hoạch. Hãy quay lại danh sách và thử lại.") } }
        }
    }
    private fun editSaved() {
        val s = state.value; val plan = s.saved?.plan ?: return
        if (s.frozen || plan.status !in editablePlans) return
        mutable.update { it.copy(step = PlanStep.BUDGET, editing = true, draft = PlanDraft.from(plan), maxStores = plan.maxStores, message = null, errors = emptyMap()) }
    }
    private fun save() {
        val s = state.value
        if (s.saving || s.opening || s.retrySeconds > 0 || s.step != PlanStep.CATEGORIES) return
        val errors = draftErrors(s)
        if (errors.isNotEmpty()) { mutable.update { it.copy(errors = errors) }; return }
        val template = s.template?.takeIf { !s.editing }
        val mutation = s.pending ?: PlanMutation(UUID.randomUUID().toString(), if (template != null)
            org.json.JSONObject(s.draft.body()).put("expected_template_version", template.version).toString()
            else s.draft.body(if (s.editing) s.saved?.plan?.version else null), if (s.editing) s.saved?.plan?.id else null)
        mutable.update { it.copy(saving = true, pending = mutation, errors = emptyMap(), message = null) }
        formJob = scope.launch {
            try {
                if (template != null) {
                    val run = gateway.reuseTemplate(template.id, mutation)
                    val view = gateway.plan(run.planId); currentCoroutineContext().ensureActive()
                    mutable.update { it.copy(saving = false, pending = null, saved = view, draft = PlanDraft.from(view.plan), step = PlanStep.DETAIL,
                        maxStores = view.plan.maxStores, message = null) }
                    loadPlans()
                    poll(run)
                    return@launch
                }
                val saved = gateway.savePlan(mutation)
                currentCoroutineContext().ensureActive()
                mutable.update { it.copy(saving = false, pending = null, saved = saved, draft = PlanDraft.from(saved.plan),
                    step = PlanStep.DETAIL, editing = false, message = "Đã lưu kế hoạch.") }
                loadPlans()
                browse()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (ended(failure)) return@launch
                if (failure is AuthFailure.Http && failure.status == 429) {
                    val seconds = failure.retryAfter?.coerceIn(1, 3600) ?: 1
                    mutable.update { it.copy(saving = false, retrySeconds = seconds, message = "Thao tác quá nhanh. Hãy chờ rồi thử lưu lại.") }
                    retryJob?.cancel()
                    retryJob = scope.launch { repeat(seconds) { delay(1000); mutable.update { it.copy(retrySeconds = (it.retrySeconds - 1).coerceAtLeast(0)) } } }
                } else if (failure is AuthFailure.Http && failure.status in 400..499) {
                    val conflict = failure.code == "VERSION_CONFLICT"
                    val fields = failure.fields.mapValues { (field, _) -> when (field) {
                        "budget" -> "Kiểm tra ngân sách và đơn vị tiền."
                        "selections" -> "Nơi mua không còn hợp lệ. Hãy chọn lại."
                        "category_ids" -> "Nhóm hàng không còn hợp lệ. Hãy chọn lại."
                        else -> "Kiểm tra thông tin đã nhập."
                    } }
                    mutable.update { it.copy(saving = false, pending = null, errors = fields, conflict = conflict,
                        step = when { "budget" in fields -> PlanStep.BUDGET; "selections" in fields -> PlanStep.STORES; else -> it.step },
                        message = if (conflict) "Kế hoạch đã thay đổi trên thiết bị khác." else "Chưa lưu được kế hoạch. Kiểm tra lại thông tin hoặc tải lại dữ liệu.") }
                } else mutable.update { it.copy(saving = false, message = "Chưa xác nhận được kết quả lưu. Nhấn Thử lưu lại để gửi đúng yêu cầu cũ, tránh tạo nháp trùng.") }
            }
        }
    }
    private fun reuseEdit(change: (ReuseState) -> ReuseState) {
        val r = state.value.reuse ?: return
        if (r.polling || r.accepting) return
        mutable.update { it.copy(reuse = change(r).copy(error = null)) }
    }
    /** API-TEMPLATE-06 until the catalog refresh of the new Draft settles. Runs in formJob, so leaving the flow cancels it. */
    private suspend fun poll(start: ReuseRun) {
        var run = start
        mutable.update { it.copy(reuse = ReuseState(run, polling = true)) }
        try {
            if (run.status !in setOf("QUEUED", "RUNNING")) run = gateway.reuseRun(run.planId, run.id)
            repeat(80) { if (run.status in setOf("QUEUED", "RUNNING")) { delay(1500); run = gateway.reuseRun(run.planId, run.id) } }
            val view = gateway.plan(run.planId); currentCoroutineContext().ensureActive()
            // Only exact matches are preselected, with the cheapest known price; the User can untick or pick another place.
            val chosen = run.matches.filter { it.type == "EXACT" && it.candidates.isNotEmpty() }.associate { it.templateItemId to it.candidates.first().ref.id }
            mutable.update { it.copy(saved = view, draft = PlanDraft.from(view.plan), reuse = ReuseState(run, chosen, error = when (run.status) {
                "SUCCEEDED" -> null
                "FAILED", "INVALIDATED" -> run.error ?: "Chưa tải được sản phẩm cho kế hoạch mới."
                else -> "Tải giá mới lâu hơn dự kiến. Kế hoạch đã được lưu; hãy thử kiểm tra lại."
            })) }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            if (!ended(failure)) mutable.update { it.copy(reuse = ReuseState(run, error = "Chưa kiểm tra được kết quả. Kế hoạch đã được lưu; hãy thử lại.")) }
        }
    }
    private fun acceptMatches() {
        val s = state.value; val r = s.reuse ?: return; val view = s.saved ?: return
        if (r.polling || r.accepting || r.chosen.isEmpty() || r.run.status != "SUCCEEDED") return
        val matches = org.json.JSONArray(r.chosen.mapNotNull { (itemId, offerId) ->
            val item = r.run.items.firstOrNull { it.id == itemId } ?: return@mapNotNull null
            val offer = r.run.matches.firstOrNull { it.templateItemId == itemId }?.candidates?.firstOrNull { it.ref.id == offerId } ?: return@mapNotNull null
            org.json.JSONObject().put("template_item_id", itemId).put("offer_ref", org.json.JSONObject().put("kind", offer.ref.kind).put("id", offer.ref.id))
                .put("expected_offer_version", offer.version).put("quantity", item.quantity.value)
        })
        val body = org.json.JSONObject().put("expected_version", view.plan.version).put("run_id", r.run.id).put("matches", matches).toString()
        mutable.update { it.copy(reuse = r.copy(accepting = true, error = null)) }
        formJob = scope.launch {
            try {
                val filled = gateway.acceptMatches(view.plan.id, PlanMutation(UUID.randomUUID().toString(), body, view.plan.id)); currentCoroutineContext().ensureActive()
                mutable.update { it.copy(saved = filled, draft = PlanDraft.from(filled.plan), reuse = null, template = null, listOpen = true) }
                list.open(filled); loadPlans()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (ended(failure)) return@launch
                val code = (failure as? AuthFailure.Http)?.code
                // A changed price or Plan needs a fresh review; reload the Run instead of resending an old consent.
                if (code in setOf("PRICE_CHANGED", "VERSION_CONFLICT", "OFFER_UNAVAILABLE")) {
                    poll(r.run.copy(status = "RUNNING"))
                    mutable.update { it.copy(reuse = it.reuse?.copy(error = "Giá hoặc kế hoạch vừa thay đổi. Hãy kiểm tra lại các món rồi thêm.")) }
                } else mutable.update { it.copy(reuse = r.copy(error = when (code) {
                    "DUPLICATE_ITEM" -> "Một món đã có trong kế hoạch. Bỏ chọn món đó rồi thử lại."
                    null -> "Chưa thêm được món. Kiểm tra kết nối và thử lại."
                    else -> "Chưa thêm được món ($code)."
                })) }
            }
        }
    }
    private fun browse() {
        val view=state.value.saved ?: return
        if(state.value.saving || state.value.opening) return
        mutable.update { it.copy(catalogOpen=true) }
        catalog.open(view)
    }
    private fun ended(failure: Exception): Boolean {
        if (failure !is AuthFailure.SessionEnded) return false
        clear(); onSessionEnded(); return true
    }
}

/** API-PLAN-05: anything but a Plan being shopped. The server keeps Session/History of a finalized one. */
val ShoppingPlan.deletable: Boolean get() = status != PlanState.IN_PROGRESS
val editablePlans = setOf(PlanState.DRAFT, PlanState.BROWSING_PRODUCTS, PlanState.BUILDING_LIST, PlanState.COMPARING, PlanState.OPTIMIZING)
fun PlanUiState.placeName(selection: Selection): String = selection.storeId?.let { stores[it]?.name ?: "Chi nhánh đã lưu" }
    ?: retailers.firstOrNull { it.id == selection.retailerId }?.name ?: "Chuỗi đã lưu"
