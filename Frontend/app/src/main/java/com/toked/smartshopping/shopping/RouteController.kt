package com.toked.smartshopping.shopping

import com.toked.smartshopping.auth.AuthFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * MAP-01 + ROUTE-01 screen. Once the start is known, the branches of every retailer in the Plan are listed around it with the nearest
 * one chosen; the User may pick another branch, skip a retailer, search wider, or place a store by tapping the map.
 * `key` belongs to the request inputs: retrying the same inputs is idempotent, any change starts a new run.
 */
data class RouteUiState(
    val open: Boolean = false, val view: ShoppingPlanView? = null, val start: GeoPoint? = null,
    val retailers: List<RetailerBranches> = emptyList(), val radius: Int = NEAR, val loadingBranches: Boolean = false,
    val chosen: Map<String, BranchCandidate> = emptyMap(), val skipped: Set<String> = emptySet(), val placing: String? = null,
    val run: RouteRun? = null, val busy: Boolean = false, val locating: Boolean = false, val error: String? = null,
    val key: String = UUID.randomUUID().toString(),
    /** Camera request from the legend; `focusSeq` changes so the same point can be focused twice. */
    val focus: GeoPoint? = null, val focusSeq: Int = 0,
) {
    fun name(retailerId: String) = retailers.firstOrNull { it.retailerId == retailerId }?.name ?: "nơi mua"
    companion object { const val NEAR = 10_000; const val WIDE = 25_000 }
}
sealed interface RouteAction {
    data class Tap(val point: GeoPoint) : RouteAction
    data object Locate : RouteAction
    data class Located(val point: GeoPoint?) : RouteAction
    data class ChooseBranch(val retailerId: String, val index: Int) : RouteAction
    data class Skip(val retailerId: String) : RouteAction
    data class Unskip(val retailerId: String) : RouteAction
    data object SearchWider : RouteAction
    data class Focus(val retailerId: String) : RouteAction
    data class Place(val retailerId: String) : RouteAction
    data object Compute : RouteAction
    data object StartShopping : RouteAction
    data object Close : RouteAction
}

class RouteController(private val gateway: PlanGateway, private val scope: CoroutineScope,
    private val onStart: (ShoppingPlanView, String) -> Unit, private val onSessionEnded: () -> Unit) {
    private val mutable = MutableStateFlow(RouteUiState())
    val state = mutable.asStateFlow()
    private var job: Job? = null
    private var branchJob: Job? = null

    fun open(view: ShoppingPlanView) {
        if (view.currentFinalizedRevision == null) return
        clear(); mutable.value = RouteUiState(open = true, view = view, locating = true)
    }
    fun clear() { job?.cancel(); branchJob?.cancel(); mutable.value = RouteUiState() }

    fun onAction(action: RouteAction) {
        val s = state.value
        if (s.busy && action !is RouteAction.Close) return
        when (action) {
            is RouteAction.Tap -> if (s.placing != null) {
                val point = BranchCandidate(null, "${s.name(s.placing)} (điểm bạn đặt)", null, action.point, null, "MANUAL")
                changed { it.copy(chosen = it.chosen + (s.placing to point), placing = null) }
            } else setStart(action.point)
            RouteAction.Locate -> mutable.update { it.copy(locating = true) }
            // A chosen point wins over a GPS fix that arrives later.
            is RouteAction.Located -> if (s.locating) {
                if (action.point != null) setStart(action.point)
                else mutable.update { it.copy(locating = false, error = if (it.start == null) "Chưa lấy được vị trí. Chạm lên bản đồ để chọn điểm xuất phát." else null) }
            }
            is RouteAction.ChooseBranch -> s.retailers.firstOrNull { it.retailerId == action.retailerId }?.candidates?.getOrNull(action.index)?.let { branch ->
                if (s.chosen[action.retailerId] != branch) changed { it.copy(chosen = it.chosen + (action.retailerId to branch), skipped = it.skipped - action.retailerId) }
            }
            is RouteAction.Skip -> if (action.retailerId !in s.skipped && s.retailers.count { it.retailerId !in s.skipped } > 1)
                changed { it.copy(skipped = it.skipped + action.retailerId, placing = null) }
            is RouteAction.Unskip -> if (action.retailerId in s.skipped) changed { it.copy(skipped = it.skipped - action.retailerId) }
            RouteAction.SearchWider -> if (s.radius == RouteUiState.NEAR && s.start != null) { mutable.update { it.copy(radius = RouteUiState.WIDE) }; loadBranches() }
            is RouteAction.Focus -> (s.chosen[action.retailerId]?.location ?: s.retailers.firstOrNull { it.retailerId == action.retailerId }?.candidates?.firstOrNull()?.location)
                ?.let { point -> mutable.update { it.copy(focus = point, focusSeq = it.focusSeq + 1) } }
            is RouteAction.Place -> if (s.retailers.any { it.retailerId == action.retailerId }) mutable.update { it.copy(placing = action.retailerId) }
            RouteAction.Compute -> compute()
            RouteAction.StartShopping -> {
                val route = s.run?.route ?: return
                val view = s.view ?: return
                if (route.status == "READY") { clear(); onStart(view, route.id) }
            }
            RouteAction.Close -> clear()
        }
    }

    /** Any input change makes the previous run stale and needs a new idempotency key. */
    private fun changed(update: (RouteUiState) -> RouteUiState) =
        mutable.update { update(it).copy(run = null, key = UUID.randomUUID().toString(), error = null) }

    private fun setStart(point: GeoPoint) {
        changed { it.copy(start = point, locating = false, radius = RouteUiState.NEAR) }
        loadBranches()
    }

    /** Nearest branch is preselected per retailer; a point the User placed is kept across reloads. */
    private fun loadBranches() {
        val s = state.value
        val view = s.view ?: return
        val start = s.start ?: return
        branchJob?.cancel()
        mutable.update { it.copy(loadingBranches = true) }
        branchJob = scope.launch {
            try {
                val found = gateway.routeCandidates(view.plan.id, start, s.radius)
                currentCoroutineContext().ensureActive()
                changed { current -> current.copy(loadingBranches = false, retailers = found.retailers,
                    chosen = found.retailers.mapNotNull { r ->
                        val kept = current.chosen[r.retailerId]?.takeIf { it.source == "MANUAL" || it in r.candidates }
                        (kept ?: r.candidates.firstOrNull())?.let { r.retailerId to it }
                    }.toMap()) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (failure is AuthFailure.SessionEnded) { clear(); onSessionEnded(); return@launch }
                mutable.update { it.copy(loadingBranches = false, error = message(failure, "Chưa tải được các chi nhánh gần đây. Chạm lại điểm xuất phát để thử lại.")) }
            }
        }
    }

    private fun compute() {
        val s = state.value
        val view = s.view ?: return
        val start = s.start ?: run { mutable.update { it.copy(error = "Chọn điểm xuất phát trước.") }; return }
        val stops = s.chosen.filterKeys { it !in s.skipped }.map { (retailer, b) ->
            JSONObject().put("retailer_id", retailer).put("location", point(b.location)).apply {
                if (b.placeId != null) put("place_id", b.placeId).put("name", b.name.take(200))
                b.address?.let { put("address", it.take(200)) }
            }
        }
        val body = JSONObject().put("expected_version", view.plan.version).put("plan_revision", view.currentFinalizedRevision)
            .put("start_location", point(start)).put("travel_mode", "motorcycle")
            .put("manual_stops", JSONArray(stops)).put("skipped_retailer_ids", JSONArray(s.skipped.sorted()))
        mutable.update { it.copy(busy = true, error = null) }
        job = scope.launch {
            try {
                val run = gateway.createRoute(view.plan.id, PlanMutation(s.key, body.toString(), view.plan.id))
                currentCoroutineContext().ensureActive()
                mutable.update { it.copy(busy = false, run = run) }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                if (failure is AuthFailure.SessionEnded) { clear(); onSessionEnded(); return@launch }
                mutable.update { it.copy(busy = false, error = message(failure, "Chưa tính được tuyến. Kiểm tra kết nối rồi nhấn Tính tuyến để gửi lại.")) }
            }
        }
    }
    private fun message(failure: Exception, offline: String) = tooFast(failure) ?: when ((failure as? AuthFailure.Http)?.code) {
        "MAP_PROVIDER_UNCONFIGURED" -> "Máy chủ chưa cấu hình dịch vụ bản đồ. Bạn vẫn có thể bắt đầu mua theo danh sách."
        "MAP_PROVIDER_UNAVAILABLE" -> "Dịch vụ bản đồ đang lỗi. Thử lại sau; danh sách mua vẫn dùng được."
        "VERSION_CONFLICT", "INVALID_STATE" -> "Kế hoạch đã thay đổi. Quay lại danh sách và mở lại tuyến."
        "NO_ROUTE_STOPS" -> "Chưa có nơi mua nào để tạo tuyến."
        null -> offline
        else -> "Chưa thực hiện được (${(failure as AuthFailure.Http).status} ${failure.code})."
    }
    private fun point(p: GeoPoint) = JSONObject().put("latitude", p.latitude).put("longitude", p.longitude)
}
