package com.toked.smartshopping.shopping

import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.toked.smartshopping.R

@Composable
fun PlanContent(state: PlanUiState, onAction: (PlanAction) -> Unit, modifier: Modifier = Modifier,
    catalog: CatalogUiState = CatalogUiState(), onCatalogAction: (CatalogAction)->Unit = {},
    list: ListUiState = ListUiState(), onListAction: (ListAction)->Unit = {}, onOpenStore: (PlanStore)->Unit = {}) {
    if(state.listOpen) { ListContent(list,state,onListAction,onAction,modifier);return }
    if(state.catalogOpen) { CatalogContent(catalog,state,onCatalogAction,{onAction(PlanAction.Back)},modifier,onOpenList={onAction(PlanAction.OpenList)},
        onAddCustom={onAction(PlanAction.OpenList);onListAction(ListAction.EditCustom(CustomItem(name=catalog.filter.query)))},onOpenStore=onOpenStore,
        onSuggest={onAction(PlanAction.Suggest)});return }
    BackHandler { onAction(PlanAction.Back) }
    val colors = MaterialTheme.colorScheme
    val number = when (state.step) { PlanStep.BUDGET -> 1; PlanStep.STORES -> 2; PlanStep.CATEGORIES -> 3; PlanStep.CLOSED, PlanStep.DETAIL -> 0 }
    Surface(modifier.fillMaxSize(), color = colors.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton({ onAction(PlanAction.Back) }, enabled = !state.saving && !state.opening) {
                    Icon(painterResource(R.drawable.ic_auth_arrow_back), "Quay lại")
                }
                Text(if (number == 0) "Kế hoạch của bạn" else if (state.editing) "Sửa kế hoạch" else if (state.template != null) "Tạo kế hoạch từ mẫu" else "Tạo kế hoạch", Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                if (number > 0) TextButton({ onAction(PlanAction.Cancel) }, enabled = !state.saving && !state.opening) { Text("Hủy") }
            }
            if (number > 0) PlanProgress(number)
            key(state.step) {
                Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        state.message?.let { PlanNotice(it, error = state.saved == null || state.step != PlanStep.DETAIL) }
                        if (number > 0) state.template?.let { PlanNotice("Dùng lại mẫu \"${it.name}\" (${it.items.size} món). Chọn ngân sách, nơi mua và nhóm hàng; giá sẽ được tải mới.") }
                        when (state.step) {
                            PlanStep.BUDGET -> BudgetStep(state, onAction)
                            PlanStep.STORES -> StoreStep(state, onAction)
                            PlanStep.CATEGORIES -> CategoryStep(state, onAction)
                            PlanStep.DETAIL -> state.reuse?.let { ReuseReview(state, it, onAction) } ?: PlanDetail(state)
                            PlanStep.CLOSED -> Unit
                        }
                    }
                }
            }
            Surface(shadowElevation = 3.dp, color = colors.surface) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                    Column(Modifier.widthIn(max = 560.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val inputError = when (state.step) {
                            PlanStep.BUDGET -> state.errors["budget"]
                            PlanStep.STORES -> state.errors["selections"]
                            PlanStep.CATEGORIES -> state.errors["category_ids"]
                            PlanStep.CLOSED, PlanStep.DETAIL -> null
                        }
                        inputError?.let { ErrorText(it) }
                        if (state.step == PlanStep.DETAIL && state.reuse != null) ReuseActions(state.reuse, onAction) else {
                        val canEdit = state.saved?.plan?.status in editablePlans
                        Button(onClick = { onAction(when {
                            state.step == PlanStep.DETAIL && !canEdit -> PlanAction.OpenList
                            state.step == PlanStep.DETAIL -> PlanAction.Browse
                            state.pending != null -> PlanAction.Save
                            else -> PlanAction.Continue
                        }) }, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                            enabled = !state.saving && !state.opening && state.retrySeconds == 0,
                            shape = RoundedCornerShape(16.dp), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
                            if (state.saving) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = colors.onPrimary); Spacer(Modifier.width(8.dp)) }
                            Text(when {
                                state.saving -> "Đang lưu…"
                                state.retrySeconds > 0 -> "Thử lại sau ${state.retrySeconds}s"
                                state.pending != null -> "Thử lưu lại"
                                state.step == PlanStep.DETAIL && !canEdit -> "Xem kế hoạch đã chốt"
                                state.step == PlanStep.DETAIL -> "Xem sản phẩm"
                                state.step == PlanStep.CATEGORIES && state.editing -> "Lưu thay đổi"
                                state.step == PlanStep.CATEGORIES && state.template != null -> "Tạo kế hoạch từ mẫu"
                                // Saving a new plan opens its catalog right away (PlanController.save -> browse).
                                state.step == PlanStep.CATEGORIES -> "Tạo kế hoạch & xem sản phẩm"
                                else -> "Tiếp tục"
                            }, textAlign = TextAlign.Center)
                            if (!state.saving) { Spacer(Modifier.width(8.dp)); Icon(painterResource(R.drawable.ic_auth_arrow_forward), null, Modifier.size(20.dp)) }
                        }
                        val itemCount = state.saved?.items?.size ?: 0
                        if (state.step == PlanStep.DETAIL && canEdit && itemCount > 0)
                            OutlinedButton({ onAction(PlanAction.OpenList) }, Modifier.fillMaxWidth(), enabled = !state.opening) { Text("Danh sách đã chọn ($itemCount món)") }
                        if (state.step == PlanStep.DETAIL) Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                            if(canEdit) TextButton({ onAction(PlanAction.Edit) }) { Text("Chỉnh sửa kế hoạch") }
                            TextButton({onAction(PlanAction.Back)}) {Text("Về trang chủ")}
                        }
                        else if (number > 0) Text(when (number) { 1 -> "Tiếp theo: Chọn cửa hàng"; 2 -> "Đã chọn ${state.draft.selections.size}/${state.maxStores ?: 3} nơi mua · Tiếp theo: Chọn nhóm hàng"; else -> "${state.draft.categoryIds.size} nhóm hàng đã chọn" },
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
                        }
                    }
                }
            }
        }
    }
    if (state.confirmExit) AlertDialog(onDismissRequest = { onAction(PlanAction.CancelExit) }, title = { Text("Rời biểu mẫu?") },
        text = { Text(if (state.pending != null) "Kết quả lưu chưa được xác nhận. Nên thử lưu lại để tránh tạo nháp trùng. Nếu rời form, hãy kiểm tra danh sách kế hoạch trước khi tạo lại."
            else "Thông tin chưa lưu sẽ bị bỏ. Kế hoạch đã lưu của bạn vẫn được giữ.") },
        confirmButton = { TextButton({ onAction(PlanAction.ConfirmExit) }) { Text("Rời biểu mẫu") } },
        dismissButton = { TextButton({ onAction(PlanAction.CancelExit) }) { Text("Tiếp tục chỉnh sửa") } })
    if (state.conflict) AlertDialog(onDismissRequest = { onAction(PlanAction.CancelConflict) }, title = { Text("Kế hoạch đã thay đổi") },
        text = { Text("Thiết bị khác đã cập nhật kế hoạch. Tải bản mới sẽ thay thông tin đang nhập; thay đổi của bạn chưa được ghi đè lên bản đã lưu.") },
        confirmButton = { TextButton({ onAction(PlanAction.ReloadConflict) }) { Text("Tải bản mới") } },
        dismissButton = { TextButton({ onAction(PlanAction.CancelConflict) }) { Text("Giữ thông tin đang nhập") } })
}

@Composable
private fun PlanProgress(number: Int) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("BƯỚC $number/3", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Ngân sách", "Cửa hàng", "Nhóm hàng").forEachIndexed { i, label ->
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.fillMaxWidth().height(4.dp).background(if (i < number) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant, CircleShape))
                    Text("${if (i + 1 < number) "✓" else "●"} $label", style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (i + 1 == number) FontWeight.Bold else FontWeight.Normal,
                        color = if (i < number) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun BudgetStep(state: PlanUiState, onAction: (PlanAction) -> Unit) {
    Intro("Ngân sách của bạn là bao nhiêu?", "Mức chi bạn dự định cho lần mua này.")
    Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerLowest, shadowElevation = 1.dp) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PlanIcon(R.drawable.ic_plan_wallet)
                Text("NGÂN SÁCH DỰ KIẾN", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                PlanPill("VND")
            }
            OutlinedTextField(state.draft.budget, { onAction(PlanAction.Budget(it)) }, Modifier.fillMaxWidth().semantics {
                contentDescription = "Ngân sách dự kiến"
                state.errors["budget"]?.let { error(it) }
            },
                enabled = !state.frozen, singleLine = true, placeholder = { Text("500000", style = MaterialTheme.typography.headlineLarge) },
                suffix = { Text("₫", color = MaterialTheme.colorScheme.primary) }, textStyle = MaterialTheme.typography.headlineLarge.copy(color = MaterialTheme.colorScheme.primary),
                isError = state.errors["budget"] != null, shape = RoundedCornerShape(12.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onAction(PlanAction.Continue) }))
            Text("Nhập số tiền không có dấu phân cách hàng nghìn.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Text("CHỌN NHANH", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    // Plain amounts only: no "popular"/"safe" labels without data behind them.
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf("200000", "500000", "1000000", "2000000").forEach { amount ->
            val selected = state.draft.budget.toBigDecimalOrNull()?.compareTo(amount.toBigDecimal()) == 0
            FilterChip(selected, { onAction(PlanAction.Budget(amount)) }, enabled = !state.frozen,
                label = { Text(planMoney(amount), Modifier.padding(vertical = 10.dp), fontWeight = FontWeight.SemiBold) },
                leadingIcon = if (selected) ({ Icon(painterResource(R.drawable.ic_auth_check), null, Modifier.size(18.dp)) }) else null,
                shape = RoundedCornerShape(12.dp))
        }
    }
    PlanNotice("Ngân sách chỉ là mức dự định. Nếu tổng vượt ngân sách, ứng dụng sẽ cảnh báo — bạn vẫn có thể tiếp tục và chỉnh lại sau.")
}

@Composable
private fun StoreStep(state: PlanUiState, onAction: (PlanAction) -> Unit) {
    Intro("Bạn muốn mua ở đâu?", "Chọn 1–${state.maxStores ?: 3} chuỗi cửa hàng. Chọn chi nhánh cụ thể là tùy chọn.")
    PlanSummary(state, onEdit = { onAction(PlanAction.Back) })
    SearchField(state.retailerQuery, "Tìm chuỗi cửa hàng", !state.frozen) { onAction(PlanAction.RetailerQuery(it)) }
    Text("Chuỗi cửa hàng", style = MaterialTheme.typography.titleMedium)
    state.maxStores?.let { max -> if (state.draft.selections.size >= max && state.errors["selections"] == null)
        PlanNotice("Đã đạt tối đa $max nơi mua — bỏ chọn một nơi để đổi.") }
    val choices = state.retailers.filter { (it.status == "ACTIVE" || state.draft.selections.any { s -> s.retailerId == it.id }) && it.name.matchesSearch(state.retailerQuery) }
    if (!state.referencesLoading && state.referenceError == null && choices.isEmpty()) PlanNotice(if (state.retailerQuery.isBlank())
        "Chưa có chuỗi cửa hàng khả dụng. Hãy thử tải lại sau." else "Không tìm thấy chuỗi phù hợp. Thử tên khác.")
    for (retailer in choices) RetailerCard(state, retailer, onAction)
    // Below the choices: branches load after them, and a row disappearing above would move a card from under the finger.
    ReferenceStatus(state, onAction)
    val own = state.branches.filter { it.private }
    if (own.isEmpty() && !state.referencesLoading) PlanNotice("Hay mua ở chợ hoặc tạp hóa quen? Thêm cửa hàng của bạn ở tab Bản đồ, rồi chọn ở đây.")
    if (own.isNotEmpty()) {
        Text("Cửa hàng của bạn", style = MaterialTheme.typography.titleMedium)
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surfaceContainerLowest,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
            Column(Modifier.fillMaxWidth().padding(8.dp)) {
                own.forEach { store -> PlaceOption(store.name, store.address ?: "Cửa hàng riêng của bạn",
                    store.id in state.draft.selections.mapNotNull { it.storeId }, Role.Checkbox, !state.frozen) { onAction(PlanAction.Store(store.id)) } }
            }
        }
    }
}

@Composable
private fun RetailerCard(state: PlanUiState, retailer: PlanReference, onAction: (PlanAction) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val branches = state.branchesOf(retailer.id)
    val selected = state.draft.selections.filter { it.retailerId == retailer.id }
    val chosen = selected.mapNotNull { it.storeId }
    val active = retailer.status == "ACTIVE"
    val on = selected.isNotEmpty()
    Surface(shape = RoundedCornerShape(20.dp), color = if (on) colors.secondaryContainer else colors.surfaceContainerLowest,
        border = BorderStroke(if (on) 1.5.dp else 1.dp, if (on) colors.primary else colors.outlineVariant)) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().toggleable(on, enabled = !state.frozen && state.maxStores != null,
                role = Role.Checkbox, onValueChange = { onAction(PlanAction.Retailer(retailer.id)) }).padding(horizontal = 16.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(44.dp).background(if (on) colors.surface else colors.secondaryContainer, CircleShape), contentAlignment = Alignment.Center) {
                    PlanIcon(R.drawable.ic_plan_store)
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(retailer.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(when {
                        !active -> "Không còn khả dụng · có thể bỏ chọn"
                        branches.isEmpty() -> "Giá áp dụng chung toàn chuỗi"
                        chosen.isNotEmpty() -> "Đã chọn ${chosen.size}/${branches.size} chi nhánh"
                        on -> "Tất cả ${branches.size} chi nhánh"
                        else -> "${branches.size} chi nhánh · chọn để xem"
                    }, style = MaterialTheme.typography.bodySmall, color = if (active) colors.onSurfaceVariant else colors.error)
                }
                Checkbox(on, null)
            }
            if (on && active && branches.isNotEmpty()) {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
                Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp)) {
                    Text("Mua ở chi nhánh nào?", Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    PlaceOption("Tất cả chi nhánh", "Xem sản phẩm chung của ${retailer.name}", chosen.isEmpty(), Role.RadioButton, !state.frozen) {
                        onAction(PlanAction.Chain(retailer.id))
                    }
                    branches.forEach { store ->
                        val picked = store.id in chosen
                        // Unticking the last branch falls back to the whole chain instead of dropping the retailer.
                        PlaceOption(branchLabel(store.name, retailer.name), store.address ?: "Chi nhánh ${store.name}", picked, Role.Checkbox, !state.frozen) {
                            onAction(if (picked && chosen.size == 1) PlanAction.Chain(retailer.id) else PlanAction.Store(store.id))
                        }
                    }
                }
            }
        }
    }
}

/** "Emart Phan Văn Trị" under the Emart card reads as "Phan Văn Trị". */
private fun branchLabel(name: String, retailer: String): String =
    if (name.startsWith(retailer, ignoreCase = true)) name.substring(retailer.length).trim().ifBlank { name } else name

@Composable
private fun PlaceOption(title: String, detail: String, checked: Boolean, role: Role, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(RoundedCornerShape(12.dp))
        .toggleable(checked, enabled = enabled, role = role, onValueChange = { onClick() }).padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (role == Role.RadioButton) RadioButton(checked, null, enabled = enabled) else Checkbox(checked, null, enabled = enabled)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun SearchField(value: String, label: String, enabled: Boolean, onChange: (String) -> Unit) {
    val focus = LocalFocusManager.current
    OutlinedTextField(value, { onChange(it.take(200)) }, Modifier.fillMaxWidth(), label = { Text(label) }, enabled = enabled, singleLine = true,
        shape = RoundedCornerShape(16.dp), leadingIcon = { Icon(painterResource(R.drawable.ic_catalog_search), null, Modifier.size(20.dp)) },
        trailingIcon = if (value.isEmpty()) null else ({ TextButton({ onChange("") }, enabled = enabled) { Text("Xóa") } }),
        // Results filter while typing but sit behind a tall keyboard: the search key closes it.
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }))
}

private const val CATEGORY_PREVIEW = 12

@Composable
private fun CategoryStep(state: PlanUiState, onAction: (PlanAction) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Intro("Bạn muốn mua gì?", "Chọn một hoặc nhiều nhóm hàng. Bạn chỉ thấy sản phẩm thuộc các nhóm đã chọn.")
    PlanSummary(state, onEdit = { onAction(PlanAction.Back) }, includePlaces = true)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Nhóm hàng", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
        PlanPill("${state.draft.categoryIds.size} đã chọn")
    }
    var categoryQuery by rememberSaveable { mutableStateOf("") }
    var expanded by rememberSaveable { mutableStateOf(listOf<String>()) }
    val selectedRetailers = state.draft.selections.mapNotNull { it.retailerId }.distinct()
    // The User's own store may sell anything, so it opens every category.
    val ownStore = state.draft.selections.any { it.retailerId == null }
    val availableCategories = state.categories.filter { category ->
        category.id in state.draft.categoryIds || (category.status == "ACTIVE" && (ownStore || category.retailerIds.isEmpty() || category.retailerIds.any { it in selectedRetailers }))
    }
    SearchField(categoryQuery, "Tìm nhóm hàng", !state.frozen) { categoryQuery = it }
    val matching = availableCategories.filter { it.name.matchesSearch(categoryQuery) }
    if (matching.isEmpty() && !state.referencesLoading && state.referenceError == null) PlanNotice(if (categoryQuery.isBlank())
        "Chưa có nhóm hàng khả dụng. Hãy thử tải lại, lựa chọn của bạn vẫn được giữ." else "Không có nhóm hàng phù hợp. Thử từ khóa khác.")
    // Each provider category belongs to one retailer, so grouping by the chosen places avoids look-alike duplicates.
    val groups = matching.groupBy { c -> c.retailerIds.firstOrNull { it in selectedRetailers } ?: if (c.retailerIds.isEmpty()) "" else "other" }
    for (key in selectedRetailers + listOf("", "other")) {
        val items = groups[key] ?: continue
        val title = when (key) { "" -> "Nhóm hàng chung"; "other" -> if (ownStore) "Cho cửa hàng của bạn" else "Đã chọn trước đó"; else -> state.retailers.firstOrNull { it.id == key }?.name ?: "Nơi mua đã chọn" }
        val open = categoryQuery.isNotBlank() || key in expanded
        // Keep source order so a tapped chip never jumps; selections past the preview stay visible.
        val shown = if (open) items else items.filterIndexed { i, c -> i < CATEGORY_PREVIEW || c.id in state.draft.categoryIds }
        Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerLowest, border = BorderStroke(1.dp, colors.outlineVariant)) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PlanIcon(if (key == "" || key == "other") R.drawable.ic_plan_category else R.drawable.ic_plan_store, Modifier.size(20.dp))
                    Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text("${items.count { it.id in state.draft.categoryIds }}/${items.size}", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    shown.forEach { category ->
                        val selected = category.id in state.draft.categoryIds
                        FilterChip(selected, { onAction(PlanAction.Category(category.id)) }, enabled = !state.frozen,
                            // Several chains use the same category names, so outside a chain's own card the chain is part of the label.
                            label = { Text(if (key == "other") listOfNotNull(category.name, category.retailerIds.singleOrNull()?.let(state::placeNamed)).joinToString(" · ") else category.name,
                                Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.bodyMedium) },
                            leadingIcon = if (selected) ({ Icon(painterResource(R.drawable.ic_auth_check), null, Modifier.size(18.dp)) }) else null,
                            shape = RoundedCornerShape(12.dp),
                            colors = if (category.status == "ACTIVE") FilterChipDefaults.filterChipColors()
                                else FilterChipDefaults.filterChipColors(selectedContainerColor = colors.errorContainer, selectedLabelColor = colors.onErrorContainer))
                    }
                }
                if (items.any { it.status != "ACTIVE" && it.id in state.draft.categoryIds })
                    Text("Nhóm hàng tô đỏ không còn khả dụng, hãy bỏ chọn.", style = MaterialTheme.typography.bodySmall, color = colors.error)
                if (categoryQuery.isBlank() && items.size > CATEGORY_PREVIEW) TextButton({ expanded = if (open) expanded - key else expanded + key }, enabled = !state.frozen) {
                    Text(if (open) "Thu gọn" else "Xem thêm ${items.size - CATEGORY_PREVIEW} nhóm hàng")
                }
            }
        }
    }
    ReferenceStatus(state, onAction)
    PlanNotice("Sản phẩm được lấy từ ${state.draft.selections.size} nơi mua đã chọn. Món chưa có giá sẽ ghi rõ \"Thiếu giá\", không tính là 0 ₫. Hệ thống không tự thêm món vào kế hoạch.")
}

@Composable
private fun PlanDetail(state: PlanUiState) {
    if (state.opening) { CircularProgressIndicator(); Text("Đang mở kế hoạch…"); return }
    val view = state.saved ?: return
    val plan = view.plan
    PlanPill(planStatus(plan.status))
    Text(planTitle(plan), style = MaterialTheme.typography.headlineMedium)
    PlanSummary(state, includePlaces = true)
    Text("Nhóm hàng", style = MaterialTheme.typography.titleMedium)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { plan.categoryIds.forEach { id ->
        PlanPill(state.categories.firstOrNull { it.id == id }?.name ?: "Nhóm hàng đã lưu")
    } }
    if (view.items.isNotEmpty()) {
        Text("${view.items.size} sản phẩm đã chọn", style = MaterialTheme.typography.titleMedium)
        Text("Tổng đã biết: ${planMoney(plan.budgetSummary.selectedTotal.amount.toPlainString(), plan.budget.currency)}", style = MaterialTheme.typography.bodyMedium)
        if (!plan.budgetSummary.complete) PlanNotice("Một số sản phẩm chưa có giá. Tổng tiền hiện chưa đầy đủ.")
    }
    view.warnings.forEach { PlanNotice(it.message) }
    ReferenceDetailError(state)
    PlanNotice("Kế hoạch đã được lưu. Mở danh mục để xem sản phẩm theo nơi mua và nhóm hàng đã chọn.")
}

/** TEMPLATE-02 review: exact matches are preselected, equivalents wait for the User, missing needs are listed and never priced. */
@Composable
private fun ColumnScope.ReuseReview(state: PlanUiState, reuse: ReuseState, onAction: (PlanAction) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Text("Kiểm tra món từ mẫu", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
    PlanSummary(state, includePlaces = true)
    if (reuse.polling) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.size(24.dp)); Text("Đang tải giá mới tại nơi mua đã chọn…", style = MaterialTheme.typography.bodyMedium)
    }
    reuse.error?.let { PlanNotice(it, error = true) }
    if (reuse.run.status != "SUCCEEDED") return
    val byItem = reuse.run.matches.associateBy { it.templateItemId }
    val found = reuse.run.items.filter { byItem[it.id]?.candidates?.isNotEmpty() == true }.sortedBy { byItem.getValue(it.id).type != "EXACT" }
    val firstEquivalent = found.firstOrNull { byItem.getValue(it.id).type != "EXACT" }
    val missing = reuse.run.items - found.toSet()
    if (found.isNotEmpty()) Text("Tìm thấy ${found.size} món (${reuse.chosen.size} đã chọn)", style = MaterialTheme.typography.titleMedium)
    found.forEach { item ->
        if (item == firstEquivalent) {
            Text("Tương đương, cần bạn xác nhận", style = MaterialTheme.typography.titleMedium)
            PlanNotice("Tên giống món trong mẫu nhưng là sản phẩm của nơi khác, có thể khác khối lượng. Chỉ món bạn chọn mới được thêm.")
        }
        val equivalent = byItem.getValue(item.id).type != "EXACT"
        val candidates = byItem.getValue(item.id).candidates
        val chosen = candidates.firstOrNull { it.ref.id == reuse.chosen[item.id] }
        Surface(shape = RoundedCornerShape(12.dp), color = colors.surfaceContainerLowest, border = BorderStroke(1.dp, colors.outlineVariant)) {
            Column(Modifier.fillMaxWidth().padding(8.dp)) {
                Row(Modifier.fillMaxWidth().toggleable(chosen != null, enabled = !reuse.accepting, role = Role.Checkbox) { onAction(PlanAction.ToggleMatch(item.id)) },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(chosen != null, null)
                    Column(Modifier.weight(1f)) {
                        Text(item.name, style = MaterialTheme.typography.titleSmall)
                        Text("${item.quantity.value} ${item.unit} · ${priorityLabel(item.priority)}", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                        if (equivalent) Text("Thay bằng: ${(chosen ?: candidates.first()).product?.name ?: "sản phẩm tương đương"}", style = MaterialTheme.typography.bodySmall)
                    }
                    val price = (chosen ?: candidates.first()).price
                    Text(price?.let { planMoney(it.amount.toPlainString(), it.currency) } ?: "Chưa có giá", style = MaterialTheme.typography.titleSmall,
                        color = if (price == null) colors.error else colors.primary, fontWeight = FontWeight.Bold)
                }
                // Same product at more than one chosen chain: the User picks where to buy it.
                if (candidates.size > 1) FlowRow(Modifier.padding(start = 48.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    candidates.forEach { offer ->
                        FilterChip(offer.ref.id == reuse.chosen[item.id], { onAction(PlanAction.ChooseOffer(item.id, offer.ref.id)) }, enabled = !reuse.accepting,
                            label = { Text((state.placeNamed(offer.retailerId ?: offer.storeId) ?: "Nơi mua") + " · " + (if (equivalent) "${offer.product?.name} · " else "") +
                                (offer.price?.let { planMoney(it.amount.toPlainString(), it.currency) } ?: "chưa có giá")) })
                    }
                }
            }
        }
    }
    if (missing.isNotEmpty()) {
        Text("Chưa tìm thấy ${missing.size} món", style = MaterialTheme.typography.titleMedium)
        PlanNotice("Các món này không có ở nơi mua hoặc nhóm hàng đã chọn (hoặc là món tự ghi). Bạn có thể tìm trong danh mục sau khi thêm: " +
            missing.joinToString { "${it.name} ×${it.quantity.value}" })
    }
}

@Composable
private fun ReuseActions(reuse: ReuseState, onAction: (PlanAction) -> Unit) {
    val ready = reuse.run.status == "SUCCEEDED"
    Button({ onAction(if (ready) PlanAction.AcceptMatches else PlanAction.RetryReuse) }, Modifier.fillMaxWidth().heightIn(min = 52.dp),
        enabled = !reuse.polling && !reuse.accepting && (!ready || reuse.chosen.isNotEmpty()), shape = RoundedCornerShape(16.dp)) {
        Text(when {
            reuse.polling -> "Đang tải giá mới…"
            reuse.accepting -> "Đang thêm vào kế hoạch…"
            ready && reuse.chosen.isEmpty() -> "Chọn ít nhất một món"
            ready -> "Thêm ${reuse.chosen.size} món vào kế hoạch"
            else -> "Thử kiểm tra lại"
        }, textAlign = TextAlign.Center)
    }
    TextButton({ onAction(PlanAction.SkipMatches) }, enabled = !reuse.accepting) { Text("Bỏ qua, tự chọn trong danh mục") }
}

@Composable
private fun PlanSummary(state: PlanUiState, onEdit: (() -> Unit)? = null, includePlaces: Boolean = false) {
    // Stacked rows wrap long store names instead of truncating them at any font scale.
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerLowest,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                PlanIcon(R.drawable.ic_plan_wallet, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Ngân sách: ", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(planMoney(state.draft.budget, state.draft.currency), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Bold)
                if (onEdit != null) TextButton(onEdit, enabled = !state.frozen) { Text("Sửa") }
            }
            if (includePlaces) {
                HorizontalDivider(Modifier.padding(vertical = 6.dp), color = MaterialTheme.colorScheme.outlineVariant)
                Row(Modifier.padding(vertical = 6.dp)) {
                    PlanIcon(R.drawable.ic_plan_store, Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Nơi mua đã chọn", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        state.draft.selections.forEach { selection -> Text("${state.placeName(selection)} · ${if (selection.storeId == null) "Cả chuỗi" else if (selection.retailerId == null) "Cửa hàng của bạn" else "Chi nhánh cụ thể"}",
                            style = MaterialTheme.typography.bodyMedium) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReferenceStatus(state: PlanUiState, onAction: (PlanAction) -> Unit) {
    if (state.referencesLoading) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.size(24.dp)); Text("Đang tải dữ liệu…", style = MaterialTheme.typography.bodyMedium)
    }
    state.referenceError?.let { PlanNotice(it, error = true); OutlinedButton({ onAction(PlanAction.RetryReferences) }) { Text("Tải lại dữ liệu") } }
}
@Composable private fun ReferenceDetailError(state: PlanUiState) {
    state.referenceError?.let { PlanNotice("Chưa tải được tên nơi mua hoặc nhóm hàng. Thông tin kế hoạch vẫn được giữ.") }
}
@Composable private fun Intro(title: String, description: String) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.headlineMedium)
        Text(description, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
@Composable private fun PlanPill(text: String) {
    Surface(shape = CircleShape, color = MaterialTheme.colorScheme.secondaryContainer) {
        Text(text, Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
    }
}
@Composable private fun PlanNotice(text: String, error: Boolean = false) {
    Surface(shape = RoundedCornerShape(16.dp), color = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer) {
        Text(text, Modifier.fillMaxWidth().padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodyMedium,
            color = if (error) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer)
    }
}
@Composable private fun ErrorText(text: String) {
    Text(text, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
}
@Composable private fun PlanIcon(@DrawableRes id: Int, modifier: Modifier = Modifier) {
    Icon(painterResource(id), null, modifier.size(24.dp), tint = MaterialTheme.colorScheme.primary)
}

@Composable
fun PlanHomeCards(state: PlanUiState, onAction: (PlanAction) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (state.plansLoading) { CircularProgressIndicator(Modifier.size(24.dp)); Text("Đang tải kế hoạch…") }
        state.plansError?.let { PlanNotice(it, error = true); TextButton({ onAction(PlanAction.ReloadPlans) }) { Text("Thử tải lại kế hoạch") } }
        if (state.plans.isEmpty() && !state.plansLoading && state.plansError == null) PlanNotice("Chưa có kế hoạch mua sắm. Bắt đầu một kế hoạch để sắp xếp nhu cầu và ngân sách.")
        state.plans.forEach { plan ->
            val summary = plan.budgetSummary
            val (badge, onBadge) = when (plan.status) {
                in editablePlans -> colors.surfaceContainerHigh to colors.onSurfaceVariant
                PlanState.EXPIRED, PlanState.CANCELLED -> colors.errorContainer to colors.onErrorContainer
                else -> colors.secondaryContainer to colors.primary
            }
            Surface(onClick = { onAction(PlanAction.Open(plan.id)) }, shape = RoundedCornerShape(12.dp), color = colors.surfaceContainerLowest,
                border = BorderStroke(1.dp, colors.outlineVariant)) {
                Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(planTitle(plan), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                        Surface(shape = RoundedCornerShape(8.dp), color = badge) {
                            Text(planStatus(plan.status), Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelSmall, color = onBadge)
                        }
                    }
                    Text("${plan.selections.size} nơi mua · Ngân sách ${planMoney(plan.budget.amount.toPlainString(), plan.budget.currency)}",
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    // Server totals only; a missing price is named, never shown as 0 ₫.
                    if (summary.selectedTotal.amount.signum() > 0) Text("Đã chọn ${planMoney(summary.selectedTotal.amount.toPlainString(), summary.selectedTotal.currency)}",
                        style = MaterialTheme.typography.bodyMedium)
                    if (summary.missingPriceItemIds.isNotEmpty()) Text("Thiếu giá ${summary.missingPriceItemIds.size} món",
                        style = MaterialTheme.typography.bodyMedium, color = colors.error, fontWeight = FontWeight.SemiBold)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        if (plan.deletable) TextButton({ onAction(PlanAction.Delete(plan.id)) }, Modifier.semantics { contentDescription = "Xóa ${planTitle(plan)}" },
                            enabled = !state.plansLoading, contentPadding = PaddingValues(horizontal = 4.dp),
                            colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) {
                            Icon(painterResource(R.drawable.ic_delete), null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("Xóa")
                        }
                        Spacer(Modifier.weight(1f))
                        Text(if (plan.status in editablePlans) "Tiếp tục chọn hàng ›" else "Xem kế hoạch ›",
                            style = MaterialTheme.typography.labelLarge, color = colors.primary)
                    }
                }
            }
        }
        if (state.nextCursor != null) OutlinedButton({ onAction(PlanAction.MorePlans) }, enabled = !state.plansLoading) { Text("Xem thêm kế hoạch") }
    }
    state.confirmDelete?.let { plan ->
        AlertDialog(onDismissRequest = { onAction(PlanAction.CancelDelete) },
            title = { Text("Xóa kế hoạch?") },
            text = { Text("${planTitle(plan)} và các món đã chọn sẽ bị xóa và không khôi phục được." +
                if (plan.revision > 0) " Lịch sử mua và mẫu đã lưu vẫn được giữ." else "") },
            dismissButton = { TextButton({ onAction(PlanAction.CancelDelete) }) { Text("Hủy") } },
            confirmButton = { TextButton({ onAction(PlanAction.ConfirmDelete) }, colors = ButtonDefaults.textButtonColors(contentColor = colors.error)) { Text("Xóa kế hoạch") } })
    }
}
