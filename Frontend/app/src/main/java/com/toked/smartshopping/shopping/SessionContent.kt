package com.toked.smartshopping.shopping

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.toked.smartshopping.R
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Checklist groups by place, in the route's visiting order when there is one; custom items (no place) last. */
internal fun checklistGroups(session: ShoppingSession): List<Pair<String?, List<SessionItem>>> {
    val order = session.route?.stops?.sortedBy { it.sequence }?.map { it.retailerId ?: it.storeId }.orEmpty()
    return session.items.groupBy { it.storeName ?: it.retailerId }.toList()
        .sortedWith(compareBy({ it.first == null }, { order.indexOf(it.second.first().let { i -> i.retailerId ?: i.storeId }).let { i -> if (i < 0) order.size else i } }))
}

/** Checklist while shopping, then the completed History. Totals are server values; a missing price is named, never 0 ₫. */
@Composable
fun SessionContent(state: SessionUiState, references: PlanUiState, onAction: (SessionAction) -> Unit, modifier: Modifier = Modifier,
    picker: CatalogUiState = CatalogUiState(), onPickerAction: (CatalogAction) -> Unit = {}, onOpenStore: (PlanStore) -> Unit = {}) {
    state.change?.takeIf { state.session != null }?.let { change ->
        CatalogContent(picker, references, onPickerAction, { onAction(SessionAction.CancelChange) }, modifier,
            pickTitle = change.replaces?.let { "Thay ${it.name}" } ?: "Thêm món đang mua", onOpenStore = onOpenStore)
        if (change.offer != null) ChangeDialog(state, change, change.offer, references, onAction)
        LocationRequest(change.locating) { onAction(SessionAction.Located(it)) }
        return
    }
    BackHandler { onAction(SessionAction.Close) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val colors = MaterialTheme.colorScheme
    val session = state.session; val history = state.history
    Surface(modifier.fillMaxSize(), color = colors.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ onAction(SessionAction.Close) }) { Icon(painterResource(R.drawable.ic_auth_arrow_back), "Quay lại") }
                Column(Modifier.weight(1f)) {
                    Text(if (history != null) "Lịch sử mua sắm" else "Đang mua sắm", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                    Text(when {
                        history != null -> "Hoàn tất lúc ${sessionTime(history.completedAt)}"
                        session != null -> "${session.items.count { it.status == "PURCHASED" }}/${session.items.count { it.status in setOf("PENDING", "PURCHASED") }} món đã mua"
                        else -> "Đang mở danh sách…"
                    }, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                if (session != null) TextButton({ onAction(SessionAction.StartChange()) }, enabled = !state.busy) { Text("+ Thêm món") }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("session-content"), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                state.error?.let { item { ListNotice(it, error = true) } }
                when {
                    history != null -> {
                        item { HistorySummary(history) }
                        items(history.items, key = { it.id }) { HistoryItem(it, historyNote(it, history.items)) }
                        item { ListNotice("Tên, số lượng và giá là bản đã lưu khi chốt kế hoạch hoặc khi thêm lúc đang mua; lịch sử không đổi theo giá mới.") }
                    }
                    session != null -> {
                        item { SessionBudget(session) }
                        // ROUTE-01: visiting order only; stop check-in (API-SESSION-08) is not part of this slice.
                        session.route?.let { route -> item {
                            ListNotice("Tuyến đi (ước lượng ${Math.round(route.durationSeconds / 60)} phút): " +
                                route.stops.joinToString(" → ") { "${it.sequence}. ${it.name}" })
                            if (route.stops.isNotEmpty()) OutlinedButton({ openGoogleMaps(context, route) }, Modifier.fillMaxWidth().padding(top = 6.dp)) {
                                Text("Dẫn đường bằng Google Maps")
                            }
                        } }
                        checklistGroups(session).forEach { (place, group) ->
                            item(key = "place-$place") {
                                val retailer = group.first().retailerId
                                // The route's branch name needs no reference load, so the header never flashes a placeholder.
                                Text(group.first().storeName ?: session.route?.stops?.firstOrNull { retailer != null && it.retailerId == retailer }?.name
                                    ?: references.retailers.firstOrNull { it.id == retailer }?.name
                                    ?: when { place == null -> "Món tự thêm"; references.referencesLoading -> "Đang tải tên nơi mua…"; else -> "Nơi mua đã chọn" },
                                    Modifier.padding(top = 6.dp), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            }
                            items(group, key = { it.id }) { ChecklistItem(it, state.busy, onAction) }
                        }
                    }
                    state.busy -> item {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            CircularProgressIndicator(Modifier.size(24.dp)); Text("Đang chuẩn bị checklist…")
                        }
                    }
                    else -> item { OutlinedButton({ onAction(SessionAction.Retry) }, Modifier.fillMaxWidth()) { Text("Thử lại") } }
                }
            }
            Surface(shadowElevation = 3.dp, color = colors.surface) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (history != null) {
                        OutlinedButton({ onAction(SessionAction.AskTemplate(historyId = history.id)) }, Modifier.fillMaxWidth(),
                            enabled = history.items.any { it.status == "PURCHASED" }) { Text("Lưu các món đã mua thành mẫu") }
                        Button({ onAction(SessionAction.Close) }, Modifier.fillMaxWidth().heightIn(min = 52.dp), shape = RoundedCornerShape(16.dp)) { Text("Đóng") }
                    } else Button({ onAction(SessionAction.AskComplete) }, Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        enabled = session != null && !state.busy, shape = RoundedCornerShape(16.dp)) {
                        Icon(painterResource(R.drawable.ic_auth_check), null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)); Text("Hoàn tất mua sắm")
                    }
                }
            }
        }
    }
    state.askRemove?.let { item ->
        AlertDialog(onDismissRequest = { onAction(SessionAction.CancelRemove) },
            title = { Text("Không mua ${item.name}?") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Bỏ khỏi lần mua này, hoặc tìm sản phẩm khác để thay. Món cũ vẫn được ghi trong lịch sử.")
                OutlinedButton({ onAction(SessionAction.StartChange(item.id)) }, Modifier.fillMaxWidth()) { Text("Tìm sản phẩm thay thế") }
                OutlinedButton({ onAction(SessionAction.Outcome(item.id, "REMOVED_BY_USER")) }, Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.error)) { Text("Bỏ sản phẩm") }
            } },
            confirmButton = { TextButton({ onAction(SessionAction.CancelRemove) }) { Text("Đóng") } })
    }
    if (state.confirmComplete && session != null) {
        val pending = session.items.filter { it.status == "PENDING" }
        AlertDialog(onDismissRequest = { onAction(SessionAction.CancelComplete) },
            title = { Text("Hoàn tất mua sắm?") },
            text = { Text(if (pending.isEmpty()) "Lần mua sắm sẽ được lưu vào lịch sử và không chỉnh sửa được nữa."
                else "Còn ${pending.size} món chưa mua sẽ được ghi là bỏ qua: ${pending.take(5).joinToString { it.name }}${if (pending.size > 5) "…" else ""}. Lần mua sắm sẽ được lưu vào lịch sử.") },
            dismissButton = { TextButton({ onAction(SessionAction.CancelComplete) }) { Text("Tiếp tục mua") } },
            confirmButton = { TextButton({ onAction(SessionAction.ConfirmComplete) }) { Text(if (pending.isEmpty()) "Hoàn tất" else "Bỏ qua và hoàn tất") } })
    }
}

/** Quantity first; for a place outside the route, the same dialog then shows what the new route costs. */
@Composable private fun ChangeDialog(state: SessionUiState, change: ItemChange, offer: Offer, references: PlanUiState, onAction: (SessionAction) -> Unit) {
    val colors = MaterialTheme.colorScheme; val route = change.route?.route
    val name = offer.product?.name ?: "sản phẩm"; val waiting = state.busy || change.locating
    AlertDialog(onDismissRequest = { onAction(SessionAction.CancelChange) },
        title = { Text(if (route != null) "Đổi tuyến đi?" else change.replaces?.let { "Thay ${it.name}?" } ?: if (change.merges != null) "Tăng số lượng?" else "Thêm món?") },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(name, style = MaterialTheme.typography.titleSmall)
            Text("${references.placeNamed(offer.retailerId ?: offer.storeId) ?: "Nơi mua đã chọn"} · " +
                (offer.price?.let { planMoney(it.amount.toPlainString(), it.currency) } ?: "chưa có giá (không tính là 0 ₫)"))
            Text(priceMeta(offer), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            change.merges?.let { Text("Món này đã có trong danh sách (${it.quantity.value} ${it.unit}). Số lượng bên dưới là tổng cần mua, tính theo giá hiện tại.") }
            if (route == null) Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Số lượng", Modifier.weight(1f))
                IconButton({ onAction(SessionAction.ChangeQuantity(-1)) }, enabled = !waiting) { Text("−", Modifier.semantics { contentDescription = "Giảm số lượng" }, style = MaterialTheme.typography.titleLarge) }
                Text(listOfNotNull(change.quantity.value, offer.product?.unit).joinToString(" "), style = MaterialTheme.typography.titleMedium)
                IconButton({ onAction(SessionAction.ChangeQuantity(1)) }, enabled = !waiting) { Text("+", Modifier.semantics { contentDescription = "Tăng số lượng" }, style = MaterialTheme.typography.titleLarge) }
            } else {
                Text("Nơi mua này chưa có trong tuyến. Tuyến mới từ vị trí hiện tại, chỉ qua nơi còn món cần mua:")
                Text(route.stops.joinToString("\n") { "${it.sequence}. ${it.name}" })
                Text(routeDelta(change.route.metersDelta, change.route.secondsDelta), fontWeight = FontWeight.SemiBold)
                Text(route.attribution.joinToString(" · "), style = MaterialTheme.typography.labelSmall)
            }
            if (change.proposal?.warnings?.any { it.code == "OVER_BUDGET" } == true) Text("Thay đổi này làm vượt ngân sách. Bạn vẫn có thể mua.", color = colors.error)
            if (change.locating) Text("Nơi mua này chưa có trong tuyến. Đang lấy vị trí để tính tuyến mới…")
            state.error?.let { Text(it, color = colors.error) }
            if (waiting) LinearProgressIndicator(Modifier.fillMaxWidth())
        } },
        dismissButton = { TextButton({ onAction(SessionAction.CancelChange) }, enabled = !state.busy) { Text(if (route != null) "Giữ tuyến cũ" else "Chọn món khác") } },
        confirmButton = { TextButton({ onAction(if (route != null) SessionAction.AcceptRoute else SessionAction.SubmitChange) }, enabled = !waiting) {
            Text(when { route != null -> "Đổi món và tuyến"; change.proposal != null -> "Thử lại"; change.replaces != null -> "Thay món"; change.merges != null -> "Cập nhật"; else -> "Thêm món" })
        } })
}
/** "Xa hơn 1,2 km · lâu hơn 5 phút" compared with what is left of the current route. */
internal fun routeDelta(meters: Double?, seconds: Double?): String {
    val km = Math.round(kotlin.math.abs(meters ?: 0.0) / 100) / 10.0; val minutes = Math.round(kotlin.math.abs(seconds ?: 0.0) / 60)
    return listOfNotNull(if (km > 0) "${if (meters!! > 0) "Xa hơn" else "Gần hơn"} ${km.toString().replace('.', ',')} km" else null,
        if (minutes > 0) "${if (seconds!! > 0) "lâu hơn" else "nhanh hơn"} $minutes phút" else null).joinToString(" · ").ifEmpty { "Gần như không đổi so với tuyến cũ" }
}

@Composable private fun SessionBudget(session: ShoppingSession) {
    val colors = MaterialTheme.colorScheme; val s = session.budget; val over = s.remainingBudget.amount.signum() < 0
    val active = session.items.count { it.status in setOf("PENDING", "PURCHASED") }
    Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerLowest) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            MoneyRow("Ngân sách", s.budget)
            MoneyRow("Đã mua", session.purchasedTotal, emphasis = colors.primary)
            MoneyRow("Dự kiến cả chuyến", s.selectedTotal)
            MoneyRow(if (over) "Vượt ngân sách" else "Còn lại", if (over) s.overBudgetAmount else s.remainingBudget, emphasis = if (over) colors.error else colors.onSurface)
            LinearProgressIndicator(progress = { if (active == 0) 0f else session.items.count { it.status == "PURCHASED" } / active.toFloat() }, modifier = Modifier.fillMaxWidth())
            if (!session.purchasedComplete) Text("Có món đã mua chưa có giá nên tổng đã mua chưa đầy đủ.", style = MaterialTheme.typography.bodySmall, color = colors.error)
            else if (!s.complete) Text("${s.missingPriceItemIds.size} món chưa có giá (không tính là 0 ₫).", style = MaterialTheme.typography.bodySmall, color = colors.error)
            if (over) Text("Vượt ngân sách chỉ là cảnh báo; bạn vẫn có thể mua tiếp.", style = MaterialTheme.typography.bodySmall, color = colors.error)
        }
    }
}

@Composable private fun ChecklistItem(item: SessionItem, busy: Boolean, onAction: (SessionAction) -> Unit) {
    val colors = MaterialTheme.colorScheme; val removed = item.status !in setOf("PENDING", "PURCHASED")
    Surface(shape = RoundedCornerShape(14.dp), color = colors.surfaceContainerLowest) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (removed) Spacer(Modifier.width(48.dp))
            else Checkbox(item.status == "PURCHASED", { onAction(SessionAction.Outcome(item.id, if (it) "PURCHASED" else "PENDING")) }, enabled = !busy,
                modifier = Modifier.semantics { contentDescription = "Đã mua ${item.name}" })
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(item.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    textDecoration = if (item.status == "PENDING") null else TextDecoration.LineThrough,
                    color = if (item.status == "PENDING") colors.onSurface else colors.onSurfaceVariant)
                Text(itemLine(item), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                Text(if (removed) outcomeLabel(item.status) else priorityLabel(item.priority), style = MaterialTheme.typography.labelSmall,
                    color = if (removed) colors.error else colors.primary)
            }
            when (item.status) {
                "PENDING" -> IconButton({ onAction(SessionAction.AskRemove(item.id)) }, enabled = !busy) {
                    Text("✕", Modifier.semantics { contentDescription = "Bỏ hoặc thay ${item.name}" }, style = MaterialTheme.typography.titleMedium, color = colors.error)
                }
                "REMOVED_BY_USER" -> TextButton({ onAction(SessionAction.Outcome(item.id, "PENDING")) }, enabled = !busy) { Text("Khôi phục") }
            }
        }
    }
}

@Composable private fun HistorySummary(history: ShoppingHistory) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.size(64.dp).background(colors.primary, CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_auth_check), null, Modifier.size(36.dp), tint = colors.onPrimary)
        }
        Text("Đã hoàn tất mua sắm", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
        Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerLowest) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MoneyRow("Tổng đã mua", history.total, emphasis = colors.primary)
                Text(historyCounts(history), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (!history.complete) Text("Có món đã mua chưa có giá nên tổng chưa đầy đủ (không tính là 0 ₫).", style = MaterialTheme.typography.bodySmall, color = colors.error)
            }
        }
    }
}

@Composable private fun HistoryItem(item: SessionItem, note: String?) {
    val colors = MaterialTheme.colorScheme; val bought = item.status == "PURCHASED"
    Surface(shape = RoundedCornerShape(14.dp), color = colors.surfaceContainerLowest) {
        Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(item.name, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(itemLine(item), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                note?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
            }
            Text(outcomeLabel(item.status), style = MaterialTheme.typography.labelMedium, color = if (bought) colors.primary else colors.error)
        }
    }
}

/** Home lists: completed sessions, newest first. `limit` shows a preview without paging controls. */
@Composable
fun HistoryCards(state: SessionUiState, onAction: (SessionAction) -> Unit, limit: Int? = null) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (limit == null) HomeListStatus(state, onAction)
        state.histories.take(limit ?: Int.MAX_VALUE).forEach { history ->
            Surface(onClick = { onAction(SessionAction.OpenHistory(history.id)) }, shape = RoundedCornerShape(12.dp), color = colors.surfaceContainerLowest,
                border = BorderStroke(1.dp, colors.outlineVariant)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Mua sắm ${sessionTime(history.completedAt)}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("Đã mua ${planMoney(history.total.amount.toPlainString(), history.total.currency)}" + if (history.complete) "" else " · thiếu giá",
                        style = MaterialTheme.typography.bodyMedium)
                    Text(historyCounts(history), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
        if (limit == null && state.historyCursor != null) OutlinedButton({ onAction(SessionAction.MoreHistories) }, enabled = !state.loading) { Text("Xem thêm lịch sử") }
    }
}

/** Home lists: saved templates (needs only, never prices). "Dùng lại" starts TEMPLATE-02 through the Plan form. */
@Composable
fun TemplateCards(state: SessionUiState, onAction: (SessionAction) -> Unit, limit: Int? = null, onReuse: (ShoppingTemplate) -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (limit == null) HomeListStatus(state, onAction)
        state.templates.take(limit ?: Int.MAX_VALUE).forEach { template ->
            Surface(shape = RoundedCornerShape(12.dp), color = colors.surfaceContainerLowest, border = BorderStroke(1.dp, colors.outlineVariant)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(template.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        TextButton({ onReuse(template) }) { Text("Dùng lại") }
                        if (limit == null) IconButton({ onAction(SessionAction.DeleteTemplate(template.id)) }) {
                            Icon(painterResource(R.drawable.ic_delete), "Xóa mẫu ${template.name}", Modifier.size(22.dp), tint = colors.error)
                        }
                    }
                    Text("${template.items.size} món · lưu ${sessionTime(template.createdAt)}", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Text(template.items.take(if (limit == null) 8 else 3).joinToString(" · ") { "${it.name} ×${it.quantity.value}" } +
                        if (template.items.size > (if (limit == null) 8 else 3)) " …" else "", style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (limit == null && state.templates.isNotEmpty()) ListNotice("Mẫu chỉ lưu món, số lượng và mức ưu tiên — không lưu giá. Khi dùng lại, giá được tải mới theo nơi mua bạn chọn.")
        if (limit == null && state.templateCursor != null) OutlinedButton({ onAction(SessionAction.MoreTemplates) }, enabled = !state.loading) { Text("Xem thêm mẫu") }
    }
}

@Composable private fun HomeListStatus(state: SessionUiState, onAction: (SessionAction) -> Unit) {
    if (state.loading) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) { CircularProgressIndicator(Modifier.size(24.dp)); Text("Đang tải…") }
    state.loadError?.let { ListNotice(it, error = true); TextButton({ onAction(SessionAction.Reload) }) { Text("Thử tải lại") } }
}

/** Window-level dialogs, hosted once so they work above the finalized Plan, the History and the Home tabs. */
@Composable
fun SessionDialogs(state: SessionUiState, onAction: (SessionAction) -> Unit) {
    val colors = MaterialTheme.colorScheme
    state.template?.let { draft ->
        AlertDialog(onDismissRequest = { onAction(SessionAction.CancelTemplate) },
            title = { Text(if (draft.saved) "Đã lưu mẫu" else "Lưu thành mẫu") },
            text = {
                if (draft.saved) Text("Mẫu \"${draft.name}\" đã có trong tab Mẫu.")
                else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (draft.historyId != null) "Mẫu lấy các món đã mua trong lần này, không kèm giá." else "Mẫu lấy các món trong kế hoạch, không kèm giá.",
                        style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(draft.name, { onAction(SessionAction.TemplateName(it)) }, Modifier.fillMaxWidth().testTag("template-name"), enabled = !draft.saving,
                        label = { Text("Tên mẫu") }, placeholder = { Text("Ví dụ: Đi chợ hằng tuần") }, singleLine = true, isError = draft.error != null,
                        supportingText = draft.error?.let { message -> { Text(message) } })
                }
            },
            dismissButton = { if (!draft.saved) TextButton({ onAction(SessionAction.CancelTemplate) }, enabled = !draft.saving) { Text("Hủy") } },
            confirmButton = {
                if (draft.saved) TextButton({ onAction(SessionAction.CancelTemplate) }) { Text("Đóng") }
                else TextButton({ onAction(SessionAction.SaveTemplate) }, enabled = !draft.saving) { Text(if (draft.saving) "Đang lưu…" else "Lưu mẫu") }
            })
    }
    state.confirmDelete?.let { template ->
        AlertDialog(onDismissRequest = { onAction(SessionAction.CancelDelete) },
            title = { Text("Xóa mẫu?") },
            text = { Text("\"${template.name}\" sẽ bị xóa. Kế hoạch và lịch sử nguồn vẫn được giữ.") },
            dismissButton = { TextButton({ onAction(SessionAction.CancelDelete) }) { Text("Hủy") } },
            confirmButton = { TextButton({ onAction(SessionAction.ConfirmDelete) }, colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) { Text("Xóa mẫu") } })
    }
}

private fun itemLine(item: SessionItem) = item.price?.let { "${item.quantity.value} × ${planMoney(it.amount.toPlainString(), it.currency)}" }
    ?: "${item.quantity.value} ${item.unit} · chưa có giá"
private fun outcomeLabel(status: String) = when (status) {
    "PURCHASED" -> "Đã mua"; "REMOVED_BY_USER" -> "Đã bỏ"; "SKIPPED_AT_COMPLETION" -> "Bỏ qua khi hoàn tất"; "REPLACED" -> "Đã thay thế"; else -> "Chưa mua"
}
/** US-28: how an item differs from the Plan that was finalized. */
internal fun historyNote(item: SessionItem, items: List<SessionItem>): String? {
    fun named(other: SessionItem?) = other?.let { "${it.name} ×${it.quantity.value}" }
    return named(items.firstOrNull { it.replacesId == item.id })?.let { "Thay bằng $it" }
        ?: named(items.firstOrNull { it.id == item.replacesId })?.let { "Thay cho $it" }
        ?: if (item.origin == "ADDED_DURING_SHOPPING") "Thêm lúc mua" else null
}
internal fun historyCounts(history: ShoppingHistory): String {
    val wanted = history.items.count { it.status != "REPLACED" }
    val bought = history.items.count { it.status == "PURCHASED" }
    return "$bought/$wanted món đã mua" + (wanted - bought).let { if (it > 0) " · $it món không mua" else "" }
}
internal fun sessionTime(timestamp: String): String = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm").withZone(ZoneId.systemDefault()).format(Instant.parse(timestamp))
