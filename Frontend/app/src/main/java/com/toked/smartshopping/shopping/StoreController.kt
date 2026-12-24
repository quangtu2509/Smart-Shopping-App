package com.toked.smartshopping.shopping

import com.toked.smartshopping.auth.AuthFailure
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.UUID

data class StoreForm(val location: GeoPoint, val name: String = "", val address: String = "") { val valid get() = name.isNotBlank() }
/** `id` null adds a product. A name that comes from the shared catalog (`custom` false) cannot be changed here. */
data class ProductForm(val id: String? = null, val name: String = "", val categoryId: String? = null, val unit: String = "", val packageSize: String = "",
    val active: Boolean = true, val custom: Boolean = true) {
    val size: BigDecimal? get() = packageSize.trim().replace(',', '.').toBigDecimalOrNull()
    val valid get() = name.isNotBlank() && categoryId != null && unit.isNotBlank() && (packageSize.isBlank() || (size?.signum() ?: 0) > 0)
}
/** `openedAt` is the observation time for a price seen today; an earlier `date` is stored as noon of that day. */
data class PriceForm(val product: StoreProduct, val amount: String = "", val inStock: Boolean = true, val openedAt: Instant = Instant.now(),
    val date: LocalDate = openedAt.atZone(ZoneId.systemDefault()).toLocalDate()) {
    val valid get() = amount.matches(Regex("[1-9][0-9]{0,14}"))
    val observedAt: Instant get() = openedAt.atZone(ZoneId.systemDefault()).let { if (date == it.toLocalDate()) openedAt else date.atTime(LocalTime.NOON).atZone(it.zone).toInstant() }
}
/** STORE-01/02: the products of one Store, with the owner's forms on top. Chain Stores are read-only. */
data class StoreUiState(
    val store: PlanStore? = null, val items: List<StoreProduct> = emptyList(), val nextCursor: String? = null, val query: String = "",
    val warnings: List<String> = emptyList(), val loading: Boolean = false, val busy: Boolean = false, val error: String? = null, val message: String? = null,
    /** Categories of the Plan being filled; null when the Store was not opened from a Plan or Session. */
    val planCategories: List<String>? = null, val categories: List<PlanReference> = emptyList(),
    val place: StoreForm? = null, val product: ProductForm? = null, val price: PriceForm? = null, val removing: StoreProduct? = null, val deleting: Boolean = false,
    /** Stores within 50 m of a new one: use one of them or create anyway. */
    val candidates: List<PlanStore> = emptyList(),
) {
    val open get() = store != null || place != null
}
sealed interface StoreAction {
    data class New(val point: GeoPoint) : StoreAction
    data class Open(val store: PlanStore, val planCategories: List<String>? = null) : StoreAction
    data object Back : StoreAction
    data object Close : StoreAction
    data class Query(val value: String) : StoreAction
    data object Search : StoreAction
    data object More : StoreAction
    data object EditStore : StoreAction
    data class Place(val form: StoreForm) : StoreAction
    data class SaveStore(val confirmDuplicate: Boolean = false) : StoreAction
    data object CancelDuplicate : StoreAction
    /** null starts a new product. */
    data class EditProduct(val product: StoreProduct?) : StoreAction
    data class Item(val form: ProductForm) : StoreAction
    data object SaveProduct : StoreAction
    data class EditPrice(val product: StoreProduct) : StoreAction
    data class Price(val form: PriceForm) : StoreAction
    data object SavePrice : StoreAction
    data object RemovePrice : StoreAction
    data class AskRemove(val product: StoreProduct) : StoreAction
    data object ConfirmRemove : StoreAction
    data object AskDelete : StoreAction
    data object ConfirmDelete : StoreAction
}

class StoreController(private val gateway: PlanGateway, private val scope: CoroutineScope, private val onSaved: (PlanStore) -> Unit, private val onSessionEnded: () -> Unit,
    private val onDeleted: (PlanStore) -> Unit = {}) {
    private val mutable = MutableStateFlow(StoreUiState())
    val state = mutable.asStateFlow()
    private var loadJob: Job? = null
    private var workJob: Job? = null
    private var addressJob: Job? = null
    private var categoryJob: Job? = null
    /** Last address filled in by the app; only that one is replaced when the pin moves. */
    private var filled = ""
    /** An unconfirmed request, resent with the same key while its body stays the same. */
    private var pending: PlanMutation? = null

    fun clear() { listOf(loadJob, workJob, addressJob, categoryJob).forEach { it?.cancel() }; pending = null; filled = ""; mutable.value = StoreUiState() }

    fun onAction(action: StoreAction) {
        val s = state.value
        if (s.busy && action !is StoreAction.Close) return
        when (action) {
            is StoreAction.New -> { clear(); mutable.value = StoreUiState(place = StoreForm(action.point)); findAddress() }
            is StoreAction.Open -> { clear(); mutable.value = StoreUiState(store = action.store, planCategories = action.planCategories); load() }
            StoreAction.Back -> when {
                s.deleting -> mutable.update { it.copy(deleting = false, error = null) }
                s.product != null || s.price != null || s.removing != null -> mutable.update { it.copy(product = null, price = null, removing = null, error = null) }
                s.place != null && s.store != null -> { addressJob?.cancel(); mutable.update { it.copy(place = null, error = null) } }
                else -> clear()
            }
            StoreAction.Close -> clear()
            is StoreAction.Query -> mutable.update { it.copy(query = action.value.take(200)) }
            StoreAction.Search -> load()
            StoreAction.More -> load(more = true)
            StoreAction.EditStore -> own()?.let { store -> store.location?.let { point ->
                filled = ""; mutable.update { it.copy(place = StoreForm(point, store.name, store.address.orEmpty()), error = null, message = null) } } }
            is StoreAction.Place -> if (s.place != null) {
                mutable.update { it.copy(place = action.form.copy(name = action.form.name.take(200), address = action.form.address.take(300)), error = null) }
                if (action.form.location != s.place.location) findAddress()
            }
            is StoreAction.SaveStore -> saveStore(action.confirmDuplicate)
            StoreAction.CancelDuplicate -> mutable.update { it.copy(candidates = emptyList()) }
            is StoreAction.EditProduct -> if (own() != null) {
                val form = action.product?.let { ProductForm(it.id, it.name, it.categoryId, it.unit, it.packageSize.orEmpty(), it.active, it.custom) } ?: ProductForm(categoryId = s.planCategories?.firstOrNull())
                mutable.update { it.copy(product = form, error = null, message = null) }; loadCategories()
            }
            is StoreAction.Item -> if (s.product != null) mutable.update { it.copy(product = action.form.copy(name = action.form.name.take(200), unit = action.form.unit.take(30)), error = null) }
            StoreAction.SaveProduct -> saveProduct()
            is StoreAction.EditPrice -> if (own() != null) { val old = action.product.offer
                mutable.update { it.copy(price = PriceForm(action.product, old?.price?.amount?.toPlainString().orEmpty(), old?.stockStatus != "OUT_OF_STOCK"), error = null, message = null) } }
            is StoreAction.Price -> if (s.price != null) mutable.update { it.copy(price = action.form, error = null) }
            StoreAction.SavePrice -> savePrice()
            StoreAction.RemovePrice -> s.price?.product?.let { product -> remove(product, offerOnly = true) }
            is StoreAction.AskRemove -> if (own() != null) mutable.update { it.copy(removing = action.product, error = null, message = null) }
            StoreAction.AskDelete -> if (own() != null) mutable.update { it.copy(deleting = true, error = null, message = null) }
            StoreAction.ConfirmDelete -> if (s.deleting) deleteStore()
            StoreAction.ConfirmRemove -> s.removing?.let { product -> remove(product, offerOnly = false) }
        }
    }
    private fun own() = state.value.store?.takeIf { it.private }

    private fun load(more: Boolean = false) {
        val s = state.value; val store = s.store ?: return
        val cursor = if (more) s.nextCursor ?: return else null
        loadJob?.cancel()
        mutable.update { it.copy(loading = true, error = null, items = if (more) it.items else emptyList(), nextCursor = null) }
        loadJob = scope.launch { guarded({ e -> mutable.update { it.copy(loading = false, nextCursor = cursor, error = message(e)) } }) {
            val page = gateway.storeCatalog(store.id, s.query.trim(), cursor); currentCoroutineContext().ensureActive()
            mutable.update { it.copy(loading = false, store = page.store, items = ((if (more) it.items else emptyList()) + page.items).distinctBy { p -> p.id }, nextCursor = page.nextCursor, warnings = page.warnings) }
        } }
    }
    private fun findAddress() {
        val form = state.value.place ?: return
        if (form.address.isNotBlank() && form.address != filled) return
        addressJob?.cancel()
        // The address is optional, so a failed lookup only leaves the field empty.
        addressJob = scope.launch { guarded({}) {
            val found = gateway.addressAt(form.location)?.label?.take(300) ?: return@guarded; currentCoroutineContext().ensureActive()
            mutable.update { s -> if (s.place?.location == form.location && s.place.address == form.address) { filled = found; s.copy(place = s.place.copy(address = found)) } else s }
        } }
    }
    private fun loadCategories() {
        if (state.value.categories.isNotEmpty() || categoryJob?.isActive == true) return
        categoryJob = scope.launch { guarded({ e -> mutable.update { it.copy(error = "Chưa tải được nhóm hàng. ${message(e)}") } }) {
            val all = gateway.allReferences("categories"); currentCoroutineContext().ensureActive()
            mutable.update { it.copy(categories = all.filter { c -> c.status == "ACTIVE" }) }
        } }
    }
    private fun mutation(body: JSONObject): PlanMutation = body.toString().let { text -> pending?.takeIf { it.body == text } ?: PlanMutation(UUID.randomUUID().toString(), text) }.also { pending = it }
    private fun saveStore(confirm: Boolean) {
        val form = state.value.place?.takeIf { it.valid } ?: return; val old = state.value.store
        val body = JSONObject().apply {
            if (old == null) { if (confirm) put("confirm_duplicate", true) } else put("expected_version", old.version)
            put("name", form.name.trim()).put("address", form.address.trim().ifEmpty { null } ?: JSONObject.NULL)
            if (form.location != old?.location) put("location", JSONObject().put("latitude", form.location.latitude).put("longitude", form.location.longitude))
        }
        mutable.update { it.copy(candidates = emptyList()) }
        work({ failure -> if (failure.code == "DUPLICATE_STORE") { mutable.update { it.copy(candidates = PlanDecoders.candidates(failure.details["candidates"])) }; true } else false }) {
            val saved = gateway.saveStore(old?.id, mutation(body)); currentCoroutineContext().ensureActive()
            addressJob?.cancel()
            mutable.update { it.copy(store = saved, place = null, message = if (old == null) "Đã lưu cửa hàng. Thêm những món bạn hay mua ở đây." else "Đã cập nhật cửa hàng.") }
            onSaved(saved)
        }
    }
    private fun saveProduct() {
        val form = state.value.product?.takeIf { it.valid } ?: return; val store = own() ?: return
        val body = JSONObject().put("expected_version", store.version).put("category_id", form.categoryId).put("unit", form.unit.trim())
            .put("package_size", form.packageSize.takeIf { it.isNotBlank() }?.let { form.size!!.toPlainString() } ?: JSONObject.NULL)
        if (form.custom) body.put("custom_name", form.name.trim())
        if (form.id != null) body.put("status", if (form.active) "ACTIVE" else "INACTIVE")
        work { changed(gateway.saveStoreProduct(store.id, form.id, mutation(body)), if (form.id == null) "Đã thêm ${form.name.trim()}. Nhập giá để dùng được trong kế hoạch." else "Đã cập nhật ${form.name.trim()}.") }
    }
    private fun savePrice() {
        val form = state.value.price?.takeIf { it.valid } ?: return; val store = own() ?: return
        val body = JSONObject().put("expected_version", store.version).put("price", form.amount).put("currency", "VND").put("observed_at", form.observedAt.toString())
            .put("stock_status", if (form.inStock) "IN_STOCK" else "OUT_OF_STOCK")
        work { changed(gateway.setStoreOffer(store.id, form.product.id, mutation(body)), "Đã lưu giá ${form.product.name}.") }
    }
    private suspend fun changed(change: StoreProductChange, message: String) {
        currentCoroutineContext().ensureActive()
        mutable.update { s -> s.copy(store = s.store?.copy(version = change.storeVersion), product = null, price = null, message = message,
            items = if (s.items.any { it.id == change.item.id }) s.items.map { if (it.id == change.item.id) change.item else it } else s.items + change.item) }
    }
    private fun remove(product: StoreProduct, offerOnly: Boolean) {
        val store = own() ?: return
        work {
            val version = gateway.removeStoreProduct(store.id, product.id, store.version, offerOnly); currentCoroutineContext().ensureActive()
            mutable.update { s -> s.copy(store = s.store?.copy(version = version), price = null, removing = null,
                items = if (offerOnly) s.items.map { if (it.id == product.id) it.copy(offer = null) else it } else s.items.filterNot { it.id == product.id },
                message = if (offerOnly) "Đã xóa giá ${product.name}." else "Đã xóa ${product.name}. Kế hoạch và lịch sử đã lưu không đổi.") }
        }
    }
    private fun deleteStore() {
        val store = own() ?: return
        fun gone() { onDeleted(store); clear() }
        // An answer lost on the way, or another device, may have deleted it already.
        work({ failure -> (failure.code == "RESOURCE_NOT_FOUND").also { if (it) gone() } }) { gateway.deleteStore(store.id, store.version); currentCoroutineContext().ensureActive(); gone() }
    }
    private fun work(handled: (AuthFailure.Http) -> Boolean = { false }, block: suspend () -> Unit) {
        mutable.update { it.copy(busy = true, error = null, message = null) }
        workJob = scope.launch { guarded({ e ->
            mutable.update { it.copy(busy = false) }
            // A definite answer ends the request; only an unconfirmed one keeps its key.
            if (e is AuthFailure.Http && e.status < 500) pending = null
            if (e !is AuthFailure.Http || !handled(e)) { mutable.update { it.copy(error = message(e)) }; if ((e as? AuthFailure.Http)?.code == "VERSION_CONFLICT") refreshVersion() }
        }) { block(); pending = null; mutable.update { it.copy(busy = false) } } }
    }
    /** The form stays open; saving again then uses the current version. */
    private fun refreshVersion() {
        val store = own() ?: return
        loadJob?.cancel()
        loadJob = scope.launch { guarded({}) {
            val page = gateway.storeCatalog(store.id, state.value.query.trim(), null); currentCoroutineContext().ensureActive()
            mutable.update { it.copy(store = page.store, items = page.items, nextCursor = page.nextCursor, loading = false) }
        } }
    }
    private suspend fun guarded(onError: (Exception) -> Unit, block: suspend () -> Unit) {
        try { block() } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { if (failure is AuthFailure.SessionEnded) { clear(); onSessionEnded() } else onError(failure) }
    }
    private fun message(failure: Exception): String {
        val http = failure as? AuthFailure.Http ?: return "Chưa thực hiện được. Kiểm tra kết nối rồi thử lại."
        return tooFast(http) ?: when (http.code) {
            "STORE_IN_USE" -> "Cửa hàng đang nằm trong kế hoạch chưa hoàn tất. Bỏ cửa hàng khỏi kế hoạch đó hoặc xóa kế hoạch trước."
            "VERSION_CONFLICT" -> "Cửa hàng vừa thay đổi ở nơi khác. Đã tải lại; kiểm tra thông tin rồi lưu lại."
            "DUPLICATE_ITEM" -> "Cửa hàng đã có món này với cùng đơn vị."
            "RESOURCE_NOT_FOUND" -> "Cửa hàng hoặc món này không còn nữa. Quay lại và mở lại cửa hàng."
            "READ_ONLY_STORE" -> "Cửa hàng của chuỗi chỉ xem được, không sửa được."
            else -> when (http.fields.keys.firstOrNull()?.substringBefore('.')) {
                "name", "custom_name" -> "Kiểm tra lại tên."
                "price" -> "Giá phải là số tiền nguyên lớn hơn 0."
                "observed_at" -> "Ngày ghi giá không được ở tương lai."
                "package_size" -> "Quy cách phải là số lớn hơn 0."
                "category_id" -> "Nhóm hàng không còn dùng được. Hãy chọn nhóm khác."
                "location" -> "Vị trí không hợp lệ. Chạm lại lên bản đồ."
                else -> "Chưa thực hiện được (${http.status} ${http.code})."
            }
        }
    }
}
