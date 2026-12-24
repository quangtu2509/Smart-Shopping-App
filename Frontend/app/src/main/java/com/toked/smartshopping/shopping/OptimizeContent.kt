package com.toked.smartshopping.shopping

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.toked.smartshopping.R
import java.math.BigDecimal

/** "So sánh giỏ" (US-14), "Tối ưu" (US-16/17) and "Gợi ý món" (SUGGEST-01). Totals are the server's; travel is shown apart and never added to them. */
@Composable
fun OptimizeContent(state: OptimizeUiState, references: PlanUiState, onAction: (OptimizeAction) -> Unit, modifier: Modifier = Modifier) {
    BackHandler { onAction(OptimizeAction.Close) }
    LocationRequest(state.locating) { onAction(OptimizeAction.Located(it)) }
    val view = state.view ?: return
    val colors = MaterialTheme.colorScheme; val baskets = state.screen == OptimizeScreen.BASKETS; val suggest = state.screen == OptimizeScreen.SUGGEST
    Surface(modifier.fillMaxSize(), color = colors.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp).heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ onAction(OptimizeAction.Close) }) { Icon(painterResource(R.drawable.ic_auth_arrow_back), "Quay lại") }
                Text(if (baskets) "So sánh giỏ" else if (suggest) "Gợi ý món" else "Tối ưu danh sách", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("optimize-content"), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state.screen == OptimizeScreen.OPTIONS) item { Modes(state, onAction) }
                state.message?.let { item { ListNotice(it) } }
                state.error?.let { item { ListNotice(it, error = true) }; item { OutlinedButton({ onAction(OptimizeAction.Retry) }, Modifier.fillMaxWidth()) { Text("Thử lại") } } }
                if (state.busy && state.run == null && state.baskets == null && state.suggestions == null) item {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) { CircularProgressIndicator(Modifier.size(24.dp)); Text("Đang tính…") }
                }
                if (baskets) state.baskets?.let { result ->
                    items(result.baskets) { BasketCard(it, result, view, references) }
                    items(result.warnings) { ListNotice(it) }
                } else if (suggest) state.suggestions?.let { run ->
                    items(run.suggestions, key = { it.id }) { SuggestionCard(it, state, references, onAction) }
                    items(run.warnings) { ListNotice(it) }
                } else state.run?.let { run ->
                    items(run.options, key = { it.id }) { OptionCard(it, state, view, references, onAction) }
                    items(run.warnings) { ListNotice(it) }
                    state.option?.assumptions?.let { list -> item { Text(list.joinToString("\n") { "• $it" }, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) } }
                }
            }
            Surface(shadowElevation = 3.dp, color = colors.surface) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)) {
                    val sum = state.suggestions?.suggestions.orEmpty().filter { it.id in state.chosen }.fold(BigDecimal.ZERO) { total, s -> total + s.impact }
                    val over = sum - view.plan.budgetSummary.remainingBudget.amount
                    if (sum.signum() > 0 && over.signum() > 0) Text("Thêm các món này sẽ vượt ngân sách ${planMoney(over.toPlainString(), view.plan.budget.currency)}",
                        Modifier.padding(bottom = 6.dp), style = MaterialTheme.typography.bodySmall, color = colors.error)
                    if (baskets) Button({ onAction(OptimizeAction.Optimize) }, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = !state.busy, shape = RoundedCornerShape(16.dp)) { Text("Tìm cách mua tốt hơn") }
                    else Button({ onAction(OptimizeAction.Accept) }, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = !state.busy && state.chosen.isNotEmpty(), shape = RoundedCornerShape(16.dp)) {
                        Text(if (suggest) (if (state.chosen.isEmpty()) "Chọn món muốn thêm" else "Thêm ${state.chosen.size} món · ${planMoney(sum.toPlainString(), view.plan.budget.currency)}")
                            else if (state.chosen.isEmpty()) "Chọn thay đổi muốn áp dụng" else "Áp dụng ${state.chosen.size} thay đổi")
                    }
                }
            }
        }
    }
    if (state.confirm) AlertDialog(onDismissRequest = { onAction(OptimizeAction.CancelEssential) }, title = { Text("Đổi món thiết yếu?") },
        text = { Text(state.essential.joinToString("\n") { "• " + actionText(it, state.option!!, view, references) }, Modifier.verticalScroll(rememberScrollState())) },
        dismissButton = { TextButton({ onAction(OptimizeAction.CancelEssential) }) { Text("Xem lại") } },
        confirmButton = { TextButton({ onAction(OptimizeAction.ConfirmEssential) }) { Text("Đồng ý đổi") } })
}

@Composable private fun Modes(state: OptimizeUiState, onAction: (OptimizeAction) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((value, label) in listOf("CHEAPEST" to "Rẻ nhất", "CONVENIENT" to "Thuận tiện", "BALANCED" to "Cân bằng"))
                FilterChip(state.mode == value, { onAction(OptimizeAction.Mode(value)) }, { Text(label) }, enabled = !state.busy)
        }
        if (state.start == null) OutlinedButton({ onAction(OptimizeAction.Locate) }, Modifier.fillMaxWidth(), enabled = !state.busy && !state.locating) {
            Text(if (state.locating) "Đang lấy vị trí…" else "Dùng vị trí hiện tại để tính thời gian đi")
        }
    }
}

@Composable private fun BasketCard(basket: Basket, all: BasketComparison, view: ShoppingPlanView, references: PlanUiState) {
    val colors = MaterialTheme.colorScheme; val currency = view.plan.budget.currency; val cheapest = all.cheapest
    Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerLowest) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(references.place(basket.selection.storeId, basket.selection.retailerId), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (cheapest != null && basket.total?.compareTo(cheapest) == 0) Text("Rẻ nhất", style = MaterialTheme.typography.labelLarge, color = colors.primary)
            }
            Text(basket.total?.let { planMoney(it.toPlainString(), currency) } ?: "Tạm tính ${planMoney(basket.subtotal.toPlainString(), currency)}", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("${basket.matched}/${basket.required} món có giá", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
            if (cheapest != null && basket.total != null && basket.total > cheapest)
                Text("Đắt hơn ${planMoney((basket.total - cheapest).toPlainString(), currency)} so với giỏ rẻ nhất", style = MaterialTheme.typography.bodySmall)
            if (basket.total == null) Text("Giỏ còn thiếu nên chưa phải tổng tiền. Thiếu: " + basket.missingItemIds.mapNotNull { id -> view.items.firstOrNull { it.id == id }?.let(::itemName) }.joinToString(", "),
                style = MaterialTheme.typography.bodySmall, color = colors.error)
        }
    }
}

@Composable private fun OptionCard(option: OptimizationOption, state: OptimizeUiState, view: ShoppingPlanView, references: PlanUiState, onAction: (OptimizeAction) -> Unit) {
    val colors = MaterialTheme.colorScheme; val selected = option.id == state.optionId; val summary = option.summary; val currency = summary.budget.currency
    Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerLowest, border = if (selected) androidx.compose.foundation.BorderStroke(2.dp, colors.primary) else null) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth().selectable(selected, enabled = !state.busy, role = Role.RadioButton) { onAction(OptimizeAction.Option(option.id)) }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected, null); Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text("Phương án ${option.rank}: ${planMoney(summary.selectedTotal.amount.toPlainString(), currency)}" + if (summary.complete) "" else " · thiếu giá", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(listOfNotNull(saving(option.savings, currency), "${option.storeCount} nơi mua", distance(option.meters), option.seconds?.let { "khoảng ${Math.round(it / 60).coerceAtLeast(1)} phút" }).joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
            if (summary.overBudgetAmount.amount.signum() > 0) Text("Vẫn vượt ngân sách ${planMoney(summary.overBudgetAmount.amount.toPlainString(), currency)}", style = MaterialTheme.typography.bodySmall, color = colors.error)
            if (selected) {
                option.actions.forEach { action ->
                    val on = action.id in state.chosen
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, enabled = !state.busy, role = Role.Checkbox) { onAction(OptimizeAction.Toggle(action.id)) }, verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(on, null); Spacer(Modifier.width(8.dp))
                        Column { Text(actionText(action, option, view, references), style = MaterialTheme.typography.bodyMedium)
                            Text(action.reason + if (action.essential) " · món thiết yếu, cần xác nhận" else "", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
                    }
                }
                if (state.chosen.size < option.actions.size) Text("Bạn chọn ${state.chosen.size}/${option.actions.size} thay đổi; tổng tiền sẽ được tính lại sau khi áp dụng.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

@Composable private fun SuggestionCard(suggestion: Suggestion, state: OptimizeUiState, references: PlanUiState, onAction: (OptimizeAction) -> Unit) {
    val colors = MaterialTheme.colorScheme; val offer = suggestion.offer; val on = suggestion.id in state.chosen
    Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerLowest) {
        Row(Modifier.fillMaxWidth().toggleable(on, enabled = !state.busy, role = Role.Checkbox) { onAction(OptimizeAction.Toggle(suggestion.id)) }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(on, null); Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(offer.product?.name ?: "Sản phẩm", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text("${suggestion.quantity.value} ${offer.product?.unit.orEmpty()} · ${planMoney(suggestion.impact.toPlainString(), offer.currency)}", style = MaterialTheme.typography.bodyMedium)
                Text("${references.place(offer.storeId, offer.retailerId)} · ${priorityLabel(suggestion.priority)}", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                Text(suggestion.reason, style = MaterialTheme.typography.labelLarge, color = colors.primary)
                suggestion.warnings.forEach { Text(it.message, style = MaterialTheme.typography.bodySmall, color = colors.error) }
            }
        }
    }
}

private fun saving(value: BigDecimal?, currency: String) = when (value?.signum()) {
    1 -> "Tiết kiệm ${planMoney(value.toPlainString(), currency)}"; -1 -> "Đắt hơn ${planMoney(value.negate().toPlainString(), currency)}"; else -> null
}
internal fun PlanUiState.place(storeId: String?, retailerId: String?) = stores[storeId]?.name ?: placeNamed(retailerId ?: storeId) ?: "Nơi mua đã chọn"
private fun actionText(action: OptimizationAction, option: OptimizationOption, view: ShoppingPlanView, references: PlanUiState): String {
    val item = view.items.firstOrNull { it.id == action.itemId } ?: return "Món trong danh sách"
    val name = itemName(item); val offer = option.offers[action.itemId]
    fun price(value: Money?) = value?.let { planMoney(it.amount.toPlainString(), it.currency) } ?: "chưa có giá"
    val change = "${price(item.selectedPriceSnapshot?.price)} → ${price(offer?.price)}"
    return when (action.kind) {
        "REMOVE_ITEM" -> "Bỏ $name (${price(item.subtotal)})"
        "REDUCE_QUANTITY" -> "Giảm $name từ ${item.quantity.value} xuống ${action.quantity?.value} ${item.unit}"
        "REPLACE_OFFER" -> "Đổi $name sang ${offer?.product?.name ?: "sản phẩm cùng loại"} ($change)"
        else -> "Mua $name tại ${references.place(offer?.storeId, offer?.retailerId)} ($change)"
    }
}
