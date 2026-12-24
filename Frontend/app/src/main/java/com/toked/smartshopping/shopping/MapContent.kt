package com.toked.smartshopping.shopping

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp

/** Stores that belong to none of the picked chains. */
internal const val OTHER_STORE = "#546E7A"

/** MAP-02: the "Bản đồ" tab. Works without a Plan and never changes one. */
@Composable
fun MapContent(state: MapUiState, onAction: (MapAction) -> Unit, modifier: Modifier = Modifier, onStoreAction: (StoreAction) -> Unit = {}) {
    val focus = LocalFocusManager.current
    val search = { focus.clearFocus(); onAction(MapAction.SearchAddress) }
    LaunchedEffect(Unit) { onAction(MapAction.Open) }
    LocationRequest(state.locating) { onAction(MapAction.Located(it)) }
    fun color(retailerId: String?) = state.picked.indexOf(retailerId).let { if (it < 0) OTHER_STORE else retailerColor(it) }
    BoxWithConstraints(modifier.fillMaxSize()) {
        // Large text on a small phone must not squeeze the map out.
        val panel = minOf(260.dp, maxHeight * 0.4f)
        Column(Modifier.fillMaxSize()) {
            OutlinedTextField(state.query, { onAction(MapAction.Query(it)) }, Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                label = { Text("Địa chỉ xuất phát") }, singleLine = true, keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { search() }),
                trailingIcon = { TextButton(search, enabled = state.query.isNotBlank() && !state.searching) { Text(if (state.searching) "Đang tìm" else "Tìm") } })
            state.addresses?.let { found ->
                Column(Modifier.fillMaxWidth().heightIn(max = 200.dp).verticalScroll(rememberScrollState()).padding(horizontal = 12.dp)) {
                    if (found.isEmpty()) Text("Không tìm thấy địa chỉ này. Thử ghi rõ hơn hoặc chạm lên bản đồ.", Modifier.padding(8.dp), style = MaterialTheme.typography.bodyMedium)
                    found.forEachIndexed { index, address ->
                        Text(address.label, Modifier.fillMaxWidth().clickable { onAction(MapAction.ChooseAddress(index)) }.heightIn(min = 48.dp).padding(8.dp),
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            if (state.retailers.isNotEmpty()) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                state.retailers.forEach { retailer ->
                    val picked = retailer.id in state.picked
                    FilterChip(picked, { onAction(MapAction.Retailer(retailer.id)) }, label = { Text(retailer.name) },
                        leadingIcon = if (picked) ({ Box(Modifier.size(12.dp).background(composeColor(color(retailer.id)), CircleShape)) }) else null)
                }
            }
            Box(Modifier.fillMaxWidth().weight(1f)) {
                ShoppingMap(state.shown.mapNotNull { store -> store.location?.let { MapMarker(store.id, it, color(store.retailerId), store.id == state.selected) } }, state.start,
                    fit = state.fit, fitKey = state.fitSeq, description = "Bản đồ cửa hàng. Chạm chấm màu để xem cửa hàng, chạm chỗ trống để chọn điểm xuất phát.",
                    onMarker = { onAction(MapAction.Select(it)) }, onTap = { onAction(MapAction.Tap(it)) }, focus = state.focus, focusSeq = state.focusSeq,
                    onArea = { onAction(MapAction.Moved(it)) })
                if (state.area != null) ElevatedButton({ onAction(MapAction.SearchArea) }, Modifier.align(Alignment.TopCenter).padding(8.dp), enabled = !state.loading) { Text("Tìm khu vực này") }
            }
            Column(Modifier.fillMaxWidth().heightIn(max = panel).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.error?.let {
                    Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = MaterialTheme.colorScheme.error)
                    TextButton({ onAction(MapAction.Retry) }) { Text("Thử lại") }
                }
                state.message?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium) }
                if (state.locating) Text("Đang lấy vị trí hiện tại…", style = MaterialTheme.typography.bodyMedium)
                else if (state.start == null) Text("Chạm lên bản đồ hoặc nhập địa chỉ để chọn điểm xuất phát.", style = MaterialTheme.typography.bodyMedium)
                else if (state.picked.isEmpty()) Text("Chọn tối đa ${MapUiState.MAX_CHAINS} chuỗi để xem chi nhánh gần nhất.", style = MaterialTheme.typography.bodyMedium)
                state.chosen?.let { StoreCard(it, state) { onStoreAction(StoreAction.Open(it)) } }
                state.nearest.forEach { NearestRow(it, state, composeColor(color(it.retailerId))) { id -> onAction(MapAction.Select(id)) } }
                if (state.searched != null && !state.loading && state.error == null) {
                    if (state.stores.isEmpty()) Text(if (state.picked.isEmpty()) "Chưa có cửa hàng nào được lưu trong khu vực này. Chọn chuỗi để tìm chi nhánh." else "Không có cửa hàng nào trong khu vực này.",
                        style = MaterialTheme.typography.bodyMedium)
                    else state.missingInArea.forEach { Text("${state.name(it)}: không có chi nhánh trong khu vực này.", style = MaterialTheme.typography.bodySmall) }
                    if (state.stores.isEmpty() || state.missingInArea.isNotEmpty()) TextButton({ onAction(MapAction.SearchWider) }) { Text("Tìm rộng hơn") }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton({ onAction(MapAction.Locate) }, enabled = !state.locating) { Text("Vị trí hiện tại") }
                    state.start?.let { point -> OutlinedButton({ onStoreAction(StoreAction.New(point)) }) { Text("+ Thêm cửa hàng của bạn tại đây") } }
                }
                // ADR-0004: attribution stays visible while a map is shown.
                Text("© OpenStreetMap contributors · Powered by Geoapify", style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun StoreCard(store: PlanStore, state: MapUiState, onOpen: () -> Unit) {
    val context = LocalContext.current
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerLow) {
        Column(Modifier.padding(12.dp)) {
            Text(store.name, style = MaterialTheme.typography.titleMedium)
            Text(listOfNotNull(state.name(store.retailerId) ?: "Cửa hàng riêng".takeIf { store.private }, store.address).joinToString("\n"), style = MaterialTheme.typography.bodySmall)
            FlowRow {
                TextButton(onOpen) { Text("Xem sản phẩm") }
                store.location?.let { point -> TextButton({ openGoogleMaps(context, point) }) { Text("Dẫn đường tới đây") } }
            }
        }
    }
}

@Composable
private fun NearestRow(nearest: NearestStore, state: MapUiState, color: androidx.compose.ui.graphics.Color, onSelect: (String) -> Unit) {
    val store = nearest.store
    Row(Modifier.fillMaxWidth().then(if (store == null) Modifier else Modifier.clickable { onSelect(store.id) }).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(12.dp).background(color, CircleShape))
        Column {
            Text(state.name(nearest.retailerId) ?: "Chuỗi", style = MaterialTheme.typography.labelLarge)
            Text(if (store == null) "Không tìm thấy chi nhánh trong 25 km." else listOfNotNull(store.name, distance(nearest.meters)?.let {
                if (nearest.kind == "STRAIGHT_LINE") "cách $it theo đường thẳng" else "đi $it"
            }, nearest.seconds?.let { "khoảng ${Math.round(it / 60).coerceAtLeast(1)} phút" }).joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        }
    }
}
