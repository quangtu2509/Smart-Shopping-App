package com.toked.smartshopping.shopping

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.toked.smartshopping.R
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Categories listed at once; the search box reaches the rest. */
private const val CATEGORY_LIMIT = 30

/**
 * STORE-01/02: products of one Store. The owner edits a private Store; a chain Store is read-only.
 * `catalog` is the Plan's or Session's catalog that receives a chosen product when the Store was opened from there.
 */
@Composable
fun StoreContent(state: StoreUiState, onAction: (StoreAction) -> Unit, references: PlanUiState, modifier: Modifier = Modifier,
    catalog: CatalogUiState = CatalogUiState(), onCatalogAction: (CatalogAction) -> Unit = {}) {
    BackHandler { onAction(StoreAction.Back) }
    val colors = MaterialTheme.colorScheme; val focus = LocalFocusManager.current
    val store = state.store; val own = store?.private == true
    Surface(modifier.fillMaxSize(), color = colors.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ onAction(StoreAction.Back) }, enabled = !state.busy) { Icon(painterResource(R.drawable.ic_auth_arrow_back), "Quay lại") }
                Text(if (state.place != null) (if (store == null) "Thêm cửa hàng của bạn" else "Sửa cửa hàng") else store?.name.orEmpty(), Modifier.weight(1f).padding(end = 8.dp),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                if (own && state.place == null) IconButton({ onAction(StoreAction.EditStore) }, enabled = !state.busy) { Icon(painterResource(R.drawable.ic_auth_edit), "Sửa cửa hàng") }
            }
            if (state.place != null) { StoreFormContent(state, state.place, onAction); return@Column }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("store-products"), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        store?.address?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
                        OutlinedTextField(state.query, { onAction(StoreAction.Query(it)) }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("Tìm trong cửa hàng này") },
                            shape = RoundedCornerShape(16.dp), leadingIcon = { Icon(painterResource(R.drawable.ic_catalog_search), null) },
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { focus.clearFocus(); onAction(StoreAction.Search) }))
                        if (own) Button({ onAction(StoreAction.EditProduct(null)) }, Modifier.fillMaxWidth(), enabled = !state.busy) { Text("+ Thêm món bán ở đây") }
                    }
                }
                state.warnings.forEach { item { ListNotice(it) } }
                // Dialogs show their own errors.
                state.error?.takeIf { state.product == null && state.price == null && state.removing == null && !state.deleting }?.let { item { ListNotice(it, error = true); TextButton({ onAction(StoreAction.Search) }) { Text("Tải lại") } } }
                state.message?.let { item { ListNotice(it) } }
                if (state.planCategories != null) { catalog.error?.let { item { ListNotice(it, error = true) } }; catalog.message?.let { item { ListNotice(it) } } }
                if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                else if (state.items.isEmpty() && state.error == null) item {
                    ListNotice(if (state.query.isNotBlank()) "Không tìm thấy món phù hợp." else if (own) "Chưa có món nào. Thêm món và giá bạn thấy ở cửa hàng này." else "Chuỗi này chưa có sản phẩm nào được tải về.")
                }
                items(if (own) state.items.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name }) else state.items, key = { it.id }) { product ->
                    StoreProductCard(product, own, state, catalog, onAction) { onCatalogAction(CatalogAction.Add(it)) }
                }
                if (state.nextCursor != null) item { OutlinedButton({ onAction(StoreAction.More) }, Modifier.fillMaxWidth(), enabled = !state.loading) { Text("Tải thêm") } }
            }
        }
    }
    if (state.planCategories != null) RaiseDialog(catalog, references, onCatalogAction)
    state.product?.let { ProductDialog(it, state, references, onAction) }
    state.price?.let { PriceDialog(it, state, onAction) }
    state.removing?.let { product ->
        AlertDialog(onDismissRequest = { onAction(StoreAction.Back) }, title = { Text("Xóa ${product.name}?") }, text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Món và giá sẽ bị xóa khỏi cửa hàng này. Món đã thêm vào kế hoạch hoặc lịch sử vẫn giữ nguyên. Nếu chỉ tạm ngừng bán, bạn có thể sửa món và tắt \"Đang bán\".")
            state.error?.let { ListNotice(it, error = true) }
        } }, dismissButton = { TextButton({ onAction(StoreAction.Back) }, enabled = !state.busy) { Text("Giữ lại") } },
            confirmButton = { TextButton({ onAction(StoreAction.ConfirmRemove) }, enabled = !state.busy) { Text("Xóa món", color = colors.error) } })
    }
}

@Composable private fun StoreProductCard(product: StoreProduct, own: Boolean, state: StoreUiState, catalog: CatalogUiState, onAction: (StoreAction) -> Unit, onAdd: (Offer) -> Unit) {
    val colors = MaterialTheme.colorScheme; val offer = product.offer
    Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerLowest) {
        Column(Modifier.fillMaxWidth().padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(product.name, style = MaterialTheme.typography.titleSmall)
                    Text(listOfNotNull(product.packageSize, product.unit).joinToString(" "), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Text(offer?.price?.let { planMoney(it.amount.toPlainString(), it.currency) } ?: "Chưa có giá", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                        color = if (offer?.price == null || offer.freshness == "EXPIRED") colors.onSurfaceVariant else colors.primary)
                    offer?.let { Text(priceMeta(it), style = MaterialTheme.typography.labelSmall, color = if (it.freshness == "EXPIRED") colors.error else colors.onSurfaceVariant) }
                    val blocked = when {
                        !product.active -> "Đang tạm ngừng bán"
                        offer?.stockStatus == "OUT_OF_STOCK" -> "Hết hàng"
                        state.planCategories == null -> null
                        offer?.price == null -> "Cần có giá mới thêm được vào danh sách"
                        product.categoryId !in state.planCategories -> "Ngoài nhóm hàng của kế hoạch"
                        else -> null
                    }
                    blocked?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = colors.error) }
                    if (blocked == null && offer != null && state.planCategories != null) FilledTonalButton({ onAdd(offer) }, enabled = catalog.adding == null && !state.busy) {
                        Text(if (catalog.adding == offer.ref) "Đang thêm…" else if (catalog.plan?.items?.any { it.offerRef == offer.ref } == true) "Đã có trong danh sách · thêm nữa" else "Thêm vào danh sách")
                    }
                }
            }
            if (own) FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton({ onAction(StoreAction.EditPrice(product)) }, enabled = !state.busy) { Text(if (offer?.price == null) "Nhập giá" else "Sửa giá") }
                TextButton({ onAction(StoreAction.EditProduct(product)) }, enabled = !state.busy) { Text("Sửa món") }
                TextButton({ onAction(StoreAction.AskRemove(product)) }, enabled = !state.busy) { Text("Xóa", color = colors.error) }
            }
        }
    }
}

@Composable private fun ColumnScope.StoreFormContent(state: StoreUiState, form: StoreForm, onAction: (StoreAction) -> Unit) {
    fun edit(value: StoreForm) = onAction(StoreAction.Place(value))
    val first = remember { form.location }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Chỉ bạn nhìn thấy cửa hàng này. Món và giá do bạn tự nhập.", style = MaterialTheme.typography.bodyMedium)
        OutlinedTextField(form.name, { edit(form.copy(name = it)) }, Modifier.fillMaxWidth(), enabled = !state.busy, singleLine = true, label = { Text("Tên cửa hàng") })
        OutlinedTextField(form.address, { edit(form.copy(address = it)) }, Modifier.fillMaxWidth(), enabled = !state.busy, label = { Text("Địa chỉ (không bắt buộc)") })
        Text("Chạm lên bản đồ nếu cần dời vị trí.", style = MaterialTheme.typography.bodySmall)
        Box(Modifier.fillMaxWidth().height(240.dp)) {
            ShoppingMap(listOf(MapMarker("store", form.location, OTHER_STORE, true)), null, fit = listOf(first), fitKey = Unit, description = "Vị trí cửa hàng. Chạm để dời.",
                onMarker = {}, onTap = { if (!state.busy) edit(form.copy(location = it)) })
        }
        Text("© OpenStreetMap contributors · Powered by Geoapify", style = MaterialTheme.typography.labelSmall)
        if (state.store != null) TextButton({ onAction(StoreAction.AskDelete) }, enabled = !state.busy) { Text("Xóa cửa hàng", color = MaterialTheme.colorScheme.error) }
        state.error?.takeIf { !state.deleting }?.let { ListNotice(it, error = true) }
    }
    Button({ onAction(StoreAction.SaveStore()) }, Modifier.fillMaxWidth().padding(16.dp).heightIn(min = 52.dp), enabled = form.valid && !state.busy) { Text(if (state.busy) "Đang lưu…" else "Lưu cửa hàng") }
    if (state.deleting) AlertDialog(onDismissRequest = { onAction(StoreAction.Back) }, title = { Text("Xóa ${state.store?.name.orEmpty()}?") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Cửa hàng cùng các món và giá bạn đã nhập ở đây sẽ bị xóa. Kế hoạch đã hoàn tất và lịch sử mua vẫn giữ nguyên.")
            state.error?.let { ListNotice(it, error = true) }
        }
    }, dismissButton = { TextButton({ onAction(StoreAction.Back) }, enabled = !state.busy) { Text("Giữ lại") } },
        confirmButton = { TextButton({ onAction(StoreAction.ConfirmDelete) }, enabled = !state.busy) { Text("Xóa hẳn", color = MaterialTheme.colorScheme.error) } })
    if (state.candidates.isNotEmpty()) AlertDialog(onDismissRequest = { onAction(StoreAction.CancelDuplicate) }, title = { Text("Đã có cửa hàng ngay gần đây") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Chạm để dùng cửa hàng có sẵn, hoặc vẫn tạo cửa hàng mới.")
            state.candidates.forEach { store -> TextButton({ onAction(StoreAction.Open(store)) }, Modifier.fillMaxWidth()) {
                Text(listOfNotNull(store.name, store.address).joinToString("\n"), Modifier.fillMaxWidth()) } }
        }
    }, dismissButton = { TextButton({ onAction(StoreAction.CancelDuplicate) }) { Text("Quay lại") } },
        confirmButton = { TextButton({ onAction(StoreAction.SaveStore(confirmDuplicate = true)) }) { Text("Vẫn tạo mới") } })
}

@Composable private fun ProductDialog(form: ProductForm, state: StoreUiState, references: PlanUiState, onAction: (StoreAction) -> Unit) {
    fun edit(value: ProductForm) = onAction(StoreAction.Item(value))
    var search by rememberSaveable(form.id) { mutableStateOf("") }
    // From a Plan only its own categories lead to a product that can be added there.
    val allowed = state.categories.filter { it.id == form.categoryId || state.planCategories == null || it.id in state.planCategories }
    val found = allowed.filter { it.id == form.categoryId || it.name.matchesSearch(search) }.sortedBy { it.id != form.categoryId }
    AlertDialog(onDismissRequest = { onAction(StoreAction.Back) }, title = { Text(if (form.id == null) "Thêm món" else "Sửa món") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(form.name, { edit(form.copy(name = it)) }, Modifier.fillMaxWidth(), enabled = !state.busy && form.custom, singleLine = true, label = { Text("Tên món") })
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(form.unit, { edit(form.copy(unit = it)) }, Modifier.weight(1f), enabled = !state.busy, singleLine = true, label = { Text("Đơn vị") }, placeholder = { Text("bó, gói…") })
                OutlinedTextField(form.packageSize, { edit(form.copy(packageSize = it.take(12))) }, Modifier.weight(1f), enabled = !state.busy, singleLine = true, label = { Text("Quy cách") },
                    placeholder = { Text("tùy chọn") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
            }
            if (form.id != null) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(form.active, enabled = !state.busy, role = Role.Switch) { edit(form.copy(active = it)) }, verticalAlignment = Alignment.CenterVertically) {
                Text("Đang bán", Modifier.weight(1f)); Switch(form.active, null)
            }
            Text(if (state.planCategories == null) "Nhóm hàng" else "Nhóm hàng (của kế hoạch này)", style = MaterialTheme.typography.labelLarge)
            if (allowed.size > 8) OutlinedTextField(search, { search = it.take(200) }, Modifier.fillMaxWidth(), singleLine = true, placeholder = { Text("Tìm nhóm hàng") })
            if (state.categories.isEmpty() && state.error == null) CircularProgressIndicator(Modifier.size(24.dp))
            found.take(CATEGORY_LIMIT).forEach { category ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(category.id == form.categoryId, enabled = !state.busy, role = Role.RadioButton) { edit(form.copy(categoryId = category.id)) },
                    verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(category.id == form.categoryId, null); Spacer(Modifier.width(8.dp))
                    // Chains use the same category names, so the chain is part of the label.
                    Text(listOfNotNull(category.name, category.retailerIds.singleOrNull()?.let(references::placeNamed)).joinToString(" · "), style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (found.size > CATEGORY_LIMIT) Text("Còn ${found.size - CATEGORY_LIMIT} nhóm hàng, gõ tên để tìm.", style = MaterialTheme.typography.bodySmall)
            state.error?.let { ListNotice(it, error = true) }
        }
    }, dismissButton = { TextButton({ onAction(StoreAction.Back) }, enabled = !state.busy) { Text("Hủy") } },
        confirmButton = { TextButton({ onAction(StoreAction.SaveProduct) }, enabled = form.valid && !state.busy) { Text("Lưu món") } })
}

private val dayFormat = DateTimeFormatter.ofPattern("dd/MM/yyyy")

@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun PriceDialog(form: PriceForm, state: StoreUiState, onAction: (StoreAction) -> Unit) {
    fun edit(value: PriceForm) = onAction(StoreAction.Price(value))
    var picking by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = { onAction(StoreAction.Back) }, title = { Text("Giá ${form.product.name}") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(form.amount, { edit(form.copy(amount = it.trim())) }, Modifier.fillMaxWidth(), enabled = !state.busy, singleLine = true, label = { Text("Giá một ${form.product.saleUnit}") },
                suffix = { Text("₫") }, isError = form.amount.isNotEmpty() && !form.valid, supportingText = { Text("Số tiền nguyên, không dấu phân cách.") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
            OutlinedButton({ picking = true }, Modifier.fillMaxWidth(), enabled = !state.busy) { Text("Ngày thấy giá: ${form.date.format(dayFormat)}") }
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(form.inStock, enabled = !state.busy, role = Role.Switch) { edit(form.copy(inStock = it)) }, verticalAlignment = Alignment.CenterVertically) {
                Text("Còn hàng", Modifier.weight(1f)); Switch(form.inStock, null)
            }
            Text("Giá quá 7 ngày sẽ ghi là hết hiệu lực và không dùng để so sánh.", style = MaterialTheme.typography.bodySmall)
            if (form.product.offer != null) TextButton({ onAction(StoreAction.RemovePrice) }, enabled = !state.busy) { Text("Xóa giá này", color = MaterialTheme.colorScheme.error) }
            state.error?.let { ListNotice(it, error = true) }
        }
    }, dismissButton = { TextButton({ onAction(StoreAction.Back) }, enabled = !state.busy) { Text("Hủy") } },
        confirmButton = { TextButton({ onAction(StoreAction.SavePrice) }, enabled = form.valid && !state.busy) { Text("Lưu giá") } })
    if (picking) {
        val today = LocalDate.now()
        val picker = rememberDatePickerState(form.date.atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli(), yearRange = today.year - 1..today.year, selectableDates = object : SelectableDates {
            override fun isSelectableDate(utcTimeMillis: Long) = !day(utcTimeMillis).isAfter(today)
        })
        DatePickerDialog({ picking = false }, confirmButton = { TextButton({ picking = false; picker.selectedDateMillis?.let { edit(form.copy(date = day(it))) } }) { Text("Chọn") } },
            dismissButton = { TextButton({ picking = false }) { Text("Hủy") } }) { DatePicker(picker) }
    }
}
/** The picker reports a day as its UTC midnight. */
private fun day(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
