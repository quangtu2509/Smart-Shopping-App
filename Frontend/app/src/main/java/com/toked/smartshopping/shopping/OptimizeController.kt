package com.toked.smartshopping.shopping

import com.toked.smartshopping.auth.AuthFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

enum class OptimizeScreen { CLOSED, BASKETS, OPTIONS, SUGGEST }
/** COMPARE-02, OPTIMIZE-01/02 and SUGGEST-01. Nothing here changes the Plan until the User accepts the ticked proposals. */
data class OptimizeUiState(
    val screen: OptimizeScreen = OptimizeScreen.CLOSED, val view: ShoppingPlanView? = null, val baskets: BasketComparison? = null,
    val mode: String = "BALANCED", val start: GeoPoint? = null, val locating: Boolean = false, val run: OptimizationRun? = null,
    val optionId: String? = null, val suggestions: SuggestionRun? = null,
    /** Ticked change ids of the option, or ticked suggestion ids. */
    val chosen: Set<String> = emptySet(),
    /** Asking for the explicit confirmation that changes to Essential items need. */
    val confirm: Boolean = false,
    val busy: Boolean = false, val error: String? = null, val message: String? = null,
) {
    val open get() = screen != OptimizeScreen.CLOSED
    val option get() = run?.options?.firstOrNull { it.id == optionId }
    val essential get() = option?.actions.orEmpty().filter { it.essential && it.id in chosen }
}
sealed interface OptimizeAction {
    data object Close : OptimizeAction
    data object Retry : OptimizeAction
    data object Optimize : OptimizeAction
    data class Mode(val value: String) : OptimizeAction
    data object Locate : OptimizeAction
    data class Located(val point: GeoPoint?) : OptimizeAction
    data class Option(val id: String) : OptimizeAction
    data class Toggle(val actionId: String) : OptimizeAction
    data object Accept : OptimizeAction
    data object ConfirmEssential : OptimizeAction
    data object CancelEssential : OptimizeAction
}

class OptimizeController(private val gateway: PlanGateway, private val scope: CoroutineScope,
    /** The Plan changed; the text is set when the User's choice was applied and the List should show it. */
    private val onPlan: (ShoppingPlanView, applied: String?) -> Unit, private val onSessionEnded: () -> Unit) {
    private val mutable = MutableStateFlow(OptimizeUiState())
    val state = mutable.asStateFlow()
    private var job: Job? = null
    /** Reused while the same acceptance has no answer yet, so a retry cannot apply twice. */
    private var pending: PlanMutation? = null
    /** The profile's optimization mode. */
    var defaultMode = "BALANCED"

    fun open(view: ShoppingPlanView, screen: OptimizeScreen) {
        job?.cancel(); pending = null
        mutable.value = OptimizeUiState(screen, view, mode = defaultMode, start = state.value.start)
        load()
    }
    fun clear() { job?.cancel(); pending = null; mutable.value = OptimizeUiState() }

    fun onAction(action: OptimizeAction) {
        val s = state.value
        when (action) {
            OptimizeAction.Close -> { job?.cancel(); mutable.value = OptimizeUiState(start = s.start) }
            OptimizeAction.Retry -> if (!s.busy) load()
            OptimizeAction.Optimize -> s.view?.let { open(it, OptimizeScreen.OPTIONS) }
            is OptimizeAction.Mode -> if (!s.busy && action.value != s.mode) { mutable.update { it.copy(mode = action.value) }; load() }
            OptimizeAction.Locate -> mutable.update { it.copy(locating = true, message = null) }
            is OptimizeAction.Located -> if (s.locating) {
                mutable.update { it.copy(locating = false, start = action.point ?: it.start,
                    message = if (action.point == null) "Chưa lấy được vị trí nên phương án chưa có thời gian đi." else null) }
                if (action.point != null) load()
            }
            is OptimizeAction.Option -> if (!s.busy) select(s.run?.options?.firstOrNull { it.id == action.id })
            is OptimizeAction.Toggle -> if (!s.busy) mutable.update { it.copy(chosen = if (action.actionId in it.chosen) it.chosen - action.actionId else it.chosen + action.actionId) }
            OptimizeAction.Accept -> if (s.essential.isNotEmpty()) mutable.update { it.copy(confirm = true) } else accept()
            OptimizeAction.ConfirmEssential -> { mutable.update { it.copy(confirm = false) }; accept() }
            OptimizeAction.CancelEssential -> mutable.update { it.copy(confirm = false) }
        }
    }
    private fun select(option: OptimizationOption?) = mutable.update { it.copy(optionId = option?.id, chosen = option?.actions.orEmpty().map { a -> a.id }.toSet()) }

    private fun load(message: String? = null) {
        val s = state.value; val plan = s.view?.plan ?: return
        job?.cancel()
        mutable.update { it.copy(busy = true, run = null, suggestions = null, optionId = null, chosen = emptySet(), error = null, message = message) }
        job = scope.launch { guarded {
            if (s.screen == OptimizeScreen.BASKETS) {
                val baskets = gateway.baskets(plan.id); currentCoroutineContext().ensureActive()
                mutable.update { it.copy(busy = false, baskets = baskets) }
            } else if (s.screen == OptimizeScreen.SUGGEST) {
                val run = gateway.suggest(plan.id, PlanMutation(UUID.randomUUID().toString(), JSONObject().put("expected_version", plan.version).toString(), plan.id)); currentCoroutineContext().ensureActive()
                mutable.update { it.copy(busy = false, suggestions = run) }
            } else {
                val body = JSONObject().put("expected_version", plan.version).put("mode", s.mode)
                s.start?.let { body.put("start_location", JSONObject().put("latitude", it.latitude).put("longitude", it.longitude)) }
                val run = gateway.optimize(plan.id, PlanMutation(UUID.randomUUID().toString(), body.toString(), plan.id)); currentCoroutineContext().ensureActive()
                mutable.update { it.copy(busy = false, run = run) }; select(run.options.firstOrNull())
            }
        } }
    }
    private fun accept() {
        val s = state.value; val plan = s.view?.plan ?: return; val suggested = s.suggestions; val option = s.option; val runId = (suggested?.id ?: s.run?.id) ?: return
        if (s.busy || s.chosen.isEmpty()) return
        val json = JSONObject().put("expected_version", plan.version)
        if (suggested != null) json.put("suggestion_ids", JSONArray(suggested.suggestions.map { it.id }.filter { it in s.chosen }))
        else json.put("option_id", (option ?: return).id).put("action_ids", JSONArray(option.actions.map { it.id }.filter { it in s.chosen }))
            .put("confirmed_essential_action_ids", JSONArray(s.essential.map { it.id }))
        val body = json.toString()
        val mutation = pending?.takeIf { it.body == body && it.planId == plan.id } ?: PlanMutation(UUID.randomUUID().toString(), body, plan.id).also { pending = it }
        mutable.update { it.copy(busy = true, error = null, message = null) }
        job = scope.launch { guarded {
            val view = if (suggested != null) gateway.acceptSuggestions(plan.id, runId, mutation) else gateway.acceptOptimization(plan.id, runId, mutation); currentCoroutineContext().ensureActive()
            pending = null; mutable.value = OptimizeUiState(start = s.start)
            onPlan(view, if (suggested != null) "Đã thêm ${s.chosen.size} món gợi ý." else "Đã áp dụng ${s.chosen.size} thay đổi. Kiểm tra lại danh sách rồi chốt.")
        } }
    }
    private suspend fun guarded(block: suspend () -> Unit) {
        try { block() } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            if (failure is AuthFailure.SessionEnded) { clear(); onSessionEnded(); return }
            val code = (failure as? AuthFailure.Http)?.code
            if (code == "VERSION_CONFLICT" || code == "RESULT_STALE") { reload(); return }
            mutable.update { it.copy(busy = false, error = tooFast(failure) ?: when {
                code == "NO_VALID_OPTIONS" && it.screen == OptimizeScreen.SUGGEST -> "Chưa có gợi ý: chưa có lịch sử mua hay sở thích phù hợp, hoặc giá đã quá 7 ngày."
                code == "EMPTY_LIST" -> "Danh sách đang trống. Thêm sản phẩm trước."
                code == "INVALID_STATE" -> "Kế hoạch đã chốt hoặc không còn chỉnh sửa được."
                failure is AuthFailure.Http -> "Chưa thực hiện được (${failure.status} ${failure.code})."
                else -> "Chưa thực hiện được. Kiểm tra kết nối và thử lại."
            }) }
        }
    }
    /** The List or its prices moved on: compute again from the current Plan instead of applying an old answer. */
    private suspend fun reload() {
        val id = state.value.view?.plan?.id ?: return
        try {
            val view = gateway.plan(id); currentCoroutineContext().ensureActive()
            pending = null; mutable.update { it.copy(busy = false, view = view) }; onPlan(view, null)
            load("Danh sách hoặc giá vừa thay đổi nên đã tính lại. Hãy xem lại trước khi áp dụng.")
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { mutable.update { it.copy(busy = false, error = "Danh sách hoặc giá vừa thay đổi. Kiểm tra kết nối và thử lại.") } }
    }
}
