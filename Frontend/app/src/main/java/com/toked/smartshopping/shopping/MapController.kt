package com.toked.smartshopping.shopping

import com.toked.smartshopping.auth.AuthFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** MAP-02 (US-20..22): exploring stores without a Plan. `stores` is what the map shows; `nearest` is the closest branch of each picked chain. */
data class MapUiState(
    val opened: Boolean = false, val locating: Boolean = false, val start: GeoPoint? = null,
    val query: String = "", val addresses: List<AddressOption>? = null, val searching: Boolean = false,
    val retailers: List<PlanReference> = emptyList(), val picked: List<String> = emptyList(),
    val nearest: List<NearestStore> = emptyList(), val stores: List<PlanStore> = emptyList(), val selected: String? = null,
    /** What the map shows now, and what the last area search covered. */
    val area: MapArea? = null, val searched: MapArea? = null,
    val loading: Boolean = false, val message: String? = null, val error: String? = null,
    /** Camera requests: `fitSeq` / `focusSeq` change so the same points can be shown twice. */
    val fit: List<GeoPoint> = emptyList(), val fitSeq: Int = 0, val focus: GeoPoint? = null, val focusSeq: Int = 0,
) {
    fun name(retailerId: String?) = retailers.firstOrNull { it.id == retailerId }?.name
    val shown: List<PlanStore> get() = (nearest.mapNotNull { it.store } + stores).distinctBy { it.id }
    val chosen: PlanStore? get() = shown.firstOrNull { it.id == selected }
    /** Picked chains the last area search found nothing for (US-22). */
    val missingInArea: List<String> get() = if (searched == null || loading) emptyList() else picked.filter { id -> stores.none { it.retailerId == id } }
    companion object { const val MAX_CHAINS = 3 }
}
sealed interface MapAction {
    data object Open : MapAction
    data object Locate : MapAction
    data class Located(val point: GeoPoint?) : MapAction
    data class Tap(val point: GeoPoint) : MapAction
    data class Query(val value: String) : MapAction
    data object SearchAddress : MapAction
    data class ChooseAddress(val index: Int) : MapAction
    data class Retailer(val id: String) : MapAction
    data class Moved(val area: MapArea) : MapAction
    data object SearchArea : MapAction
    data object SearchWider : MapAction
    data class Select(val storeId: String) : MapAction
    data object Retry : MapAction
}

class MapController(private val gateway: PlanGateway, private val scope: CoroutineScope, private val onSessionEnded: () -> Unit) {
    private val mutable = MutableStateFlow(MapUiState())
    val state = mutable.asStateFlow()
    private var job: Job? = null
    private var chainJob: Job? = null
    private var addressJob: Job? = null
    private var retry: () -> Unit = {}

    fun clear() { job?.cancel(); chainJob?.cancel(); addressJob?.cancel(); mutable.value = MapUiState() }

    /** A Store the User just created or edited shows at once, without another search. */
    fun saved(store: PlanStore) = mutable.update { if (it.opened) it.copy(stores = it.stores.filterNot { s -> s.id == store.id } + store, selected = store.id) else it }

    fun removed(store: PlanStore) = mutable.update { it.copy(stores = it.stores.filterNot { s -> s.id == store.id }, selected = it.selected.takeIf { id -> id != store.id }, message = "Đã xóa ${store.name}.") }

    fun onAction(action: MapAction) {
        val s = state.value
        when (action) {
            MapAction.Open -> {
                // Ask for the location once per login; later visits keep the start the User already has.
                if (!s.opened) mutable.update { it.copy(opened = true, locating = true) }
                if (s.retailers.isEmpty()) loadRetailers()
            }
            MapAction.Locate -> mutable.update { it.copy(locating = true) }
            // A chosen point wins over a GPS fix that arrives later.
            is MapAction.Located -> if (s.locating) {
                if (action.point != null) setStart(action.point)
                else mutable.update { it.copy(locating = false, message = "Chưa lấy được vị trí. Chạm lên bản đồ hoặc nhập địa chỉ để chọn điểm xuất phát.") }
            }
            is MapAction.Tap -> setStart(action.point)
            is MapAction.Query -> { addressJob?.cancel(); mutable.update { it.copy(query = action.value.take(200), addresses = null, searching = false) } }
            MapAction.SearchAddress -> searchAddress()
            is MapAction.ChooseAddress -> s.addresses?.getOrNull(action.index)?.let { address ->
                mutable.update { it.copy(query = address.label, addresses = null) }; setStart(address.location)
            }
            is MapAction.Retailer -> pick(action.id)
            is MapAction.Moved -> mutable.update { it.copy(area = action.area) }
            MapAction.SearchArea -> s.area?.let { searchArea(it) }
            MapAction.SearchWider -> (s.searched ?: s.area)?.let { a ->
                val (width, height) = (a.east - a.west) / 2 to (a.north - a.south) / 2
                val wide = MapArea((a.west - width).coerceAtLeast(-180.0), (a.south - height).coerceAtLeast(-90.0), (a.east + width).coerceAtMost(180.0), (a.north + height).coerceAtMost(90.0))
                show(listOf(GeoPoint(wide.south, wide.west), GeoPoint(wide.north, wide.east))); searchArea(wide)
            }
            is MapAction.Select -> s.shown.firstOrNull { it.id == action.storeId }?.let { store ->
                mutable.update { it.copy(selected = store.id, focus = store.location, focusSeq = it.focusSeq + 1) }
            }
            MapAction.Retry -> retry()
        }
    }

    private fun show(points: List<GeoPoint>) = mutable.update { it.copy(fit = points, fitSeq = it.fitSeq + 1) }
    private fun setStart(point: GeoPoint) {
        mutable.update { it.copy(start = point, locating = false, message = null, error = null, nearest = emptyList(), stores = emptyList(), searched = null, selected = null) }
        show(listOf(point)); refresh()
    }
    private fun pick(id: String) {
        val s = state.value
        if (id !in s.picked && s.picked.size == MapUiState.MAX_CHAINS) {
            mutable.update { it.copy(message = "Chỉ xem tối đa ${MapUiState.MAX_CHAINS} chuỗi cùng lúc. Bỏ bớt một chuỗi trước.") }; return
        }
        if (id !in s.picked && s.retailers.none { it.id == id }) return
        mutable.update { it.copy(picked = if (id in it.picked) it.picked - id else it.picked + id, message = null, error = null, nearest = emptyList(),
            stores = emptyList(), searched = null, selected = null) }
        refresh()
    }
    /** New start or chains: the nearest branch of each chain, or without chains the stores already known around the start. */
    private fun refresh() {
        val s = state.value
        job?.cancel()
        mutable.update { it.copy(loading = false) }
        val start = s.start ?: return
        if (s.picked.isEmpty()) searchArea(MapArea(start.longitude - AROUND, start.latitude - AROUND, start.longitude + AROUND, start.latitude + AROUND))
        else load("Chưa tìm được cửa hàng gần nhất.", ::refresh) {
            val found = gateway.nearestStores(start, s.picked)
            currentCoroutineContext().ensureActive()
            mutable.update { it.copy(nearest = found) }
            show(listOf(start) + found.mapNotNull { it.store?.location })
        }
    }
    private fun searchArea(area: MapArea): Unit = load("Chưa tải được cửa hàng trong khu vực này.", { searchArea(area) }) {
        val page = gateway.mapStores(area, state.value.picked)
        currentCoroutineContext().ensureActive()
        mutable.update { it.copy(stores = page.items.filter { store -> store.location != null }, searched = area, selected = null, message = page.warnings.firstOrNull()) }
    }
    private fun load(failed: String, again: () -> Unit, block: suspend () -> Unit) {
        job?.cancel(); retry = again
        mutable.update { it.copy(loading = true, error = null, message = null) }
        job = scope.launch { guarded({ e -> mutable.update { it.copy(loading = false, error = message(e, failed)) } }) { block(); mutable.update { it.copy(loading = false) } } }
    }
    private fun searchAddress() {
        val s = state.value
        if (s.query.isBlank()) return
        addressJob?.cancel()
        mutable.update { it.copy(searching = true, addresses = null, error = null) }
        retry = ::searchAddress
        addressJob = scope.launch { guarded({ e -> mutable.update { it.copy(searching = false, error = message(e, "Chưa tìm được địa chỉ.")) } }) {
            val found = gateway.geocode(s.query.trim(), s.start)
            currentCoroutineContext().ensureActive()
            mutable.update { it.copy(searching = false, addresses = found) }
        } }
    }
    private fun loadRetailers() {
        if (chainJob?.isActive == true) return
        chainJob = scope.launch { guarded({ e -> retry = ::loadRetailers; mutable.update { it.copy(error = message(e, "Chưa tải được danh sách chuỗi.")) } }) {
            val all = gateway.allReferences("retailers"); currentCoroutineContext().ensureActive()
            mutable.update { it.copy(retailers = all.filter { r -> r.status == "ACTIVE" }, error = null) }
        } }
    }
    private suspend fun guarded(onError: (Exception) -> Unit, block: suspend () -> Unit) {
        try { block() } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { if (failure is AuthFailure.SessionEnded) { clear(); onSessionEnded() } else onError(failure) }
    }
    private fun message(failure: Exception, what: String) = tooFast(failure) ?: when ((failure as? AuthFailure.Http)?.code) {
        "MAP_PROVIDER_UNCONFIGURED" -> "Máy chủ chưa cấu hình dịch vụ bản đồ."
        "MAP_PROVIDER_UNAVAILABLE" -> "$what Dịch vụ bản đồ đang lỗi, thử lại sau."
        null -> "$what Kiểm tra kết nối rồi thử lại."
        else -> "$what (${(failure as AuthFailure.Http).status} ${failure.code})"
    }
    /** Half the side of the first area around the start, in degrees (about 3 km). */
    private companion object { const val AROUND = 0.03 }
}
