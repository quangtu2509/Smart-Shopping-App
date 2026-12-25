@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package com.toked.smartshopping.shopping

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.toked.smartshopping.R
import java.math.BigDecimal
import java.math.RoundingMode

@Composable
fun CatalogContent(state: CatalogUiState, references: PlanUiState, onAction: (CatalogAction)->Unit, onBack: ()->Unit,
    modifier: Modifier=Modifier, imageContent: @Composable (Offer,Modifier)->Unit = { offer,imageModifier -> CatalogImage(offer,imageModifier) },
    onOpenList: ()->Unit = {}, onAddCustom: ()->Unit = {}, onOpenStore: (PlanStore)->Unit = {}, onSuggest: ()->Unit = {},
    /** Set while shopping (SESSION-03): choosing an offer for the running Session, so the finalized list's actions are hidden. */
    pickTitle: String? = null) {
    BackHandler(onBack=onBack)
    val colors=MaterialTheme.colorScheme
    val plan=state.plan?.plan
    Surface(modifier.fillMaxSize(),color=colors.background) {
        Column(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal=8.dp).heightIn(min=56.dp),verticalAlignment=Alignment.CenterVertically) {
                IconButton(onBack) { Icon(painterResource(R.drawable.ic_auth_arrow_back),"Quay lại kế hoạch") }
                Text(pickTitle ?: "Chọn sản phẩm",Modifier.weight(1f).padding(end=8.dp),maxLines=1,overflow=TextOverflow.Ellipsis,style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.SemiBold)
                if(!state.compare) IconButton({ onAction(CatalogAction.Filters(true)) }) { Icon(painterResource(R.drawable.ic_catalog_filter),"Bộ lọc sản phẩm") }
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("catalog-list"),contentPadding=PaddingValues(start=16.dp,end=16.dp,bottom=24.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                if(plan!=null && pickTitle==null) item {
                    Surface(shape=RoundedCornerShape(20.dp),color=colors.surfaceContainerLowest) {
                        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                            FlowRow(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                Text("Ngân sách kế hoạch",color=colors.onSurfaceVariant,style=MaterialTheme.typography.bodyMedium)
                                Text(planMoney(plan.budget.amount.toPlainString(),plan.budget.currency),style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold)
                            }
                            Text("${plan.selections.size} nơi mua · ${plan.categoryIds.size} nhóm hàng",style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
                            FlowRow(horizontalArrangement=Arrangement.spacedBy(16.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                                Text("Đã chọn: ${planMoney(plan.budgetSummary.selectedTotal.amount.toPlainString())}",style=MaterialTheme.typography.bodyMedium)
                                Text("Còn lại: ${planMoney(plan.budgetSummary.remainingBudget.amount.toPlainString())}",color=if(plan.budgetSummary.remainingBudget.amount.signum()<0) colors.error else colors.primary,style=MaterialTheme.typography.bodyMedium)
                            }
                            val progress=if(plan.budget.amount.signum()>0) plan.budgetSummary.selectedTotal.amount.divide(plan.budget.amount,4,java.math.RoundingMode.HALF_UP).toFloat().coerceIn(0f,1f) else 0f
                            LinearProgressIndicator(progress={progress},modifier=Modifier.fillMaxWidth(),color=colors.primary)
                            if(!plan.budgetSummary.complete) Text("Tổng tiền chưa đầy đủ vì có món thiếu giá.",color=colors.error,style=MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                item {
                    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically) {
                        val focus=LocalFocusManager.current
                        val search={focus.clearFocus();onAction(CatalogAction.Search)}
                        OutlinedTextField(state.search,{onAction(CatalogAction.Query(it))},Modifier.weight(1f),singleLine=true,
                            placeholder={Text("Tìm sản phẩm")},leadingIcon={Icon(painterResource(R.drawable.ic_catalog_search),null)},shape=RoundedCornerShape(16.dp),
                            keyboardOptions=KeyboardOptions(imeAction=ImeAction.Search),keyboardActions=KeyboardActions(onSearch={search()}))
                        IconButton(search) { Icon(painterResource(R.drawable.ic_auth_arrow_forward),"Tìm sản phẩm") }
                    }
                }
                // STORE-02: products of the User's own store live in that store, not in the chains' catalog.
                val own=plan?.selections?.mapNotNull {references.stores[it.storeId]}?.filter {it.private}.orEmpty()
                if(own.isNotEmpty() && !state.compare) items(own,key={"own-${it.id}"}) { store ->
                    OutlinedButton({onOpenStore(store)},Modifier.fillMaxWidth(),enabled=!state.refreshing) { Text("${store.name} · xem món và giá bạn nhập") }
                }
                // BR-30: from two chains on, the same catalog can be read by place or product by product.
                if((plan?.selections?.mapNotNull {it.retailerId}?.distinct()?.size ?: 0)>1) item {
                    Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        FilterChip(!state.compare,{onAction(CatalogAction.Compare(false))},label={Text("Theo nơi mua")},enabled=!state.refreshing)
                        FilterChip(state.compare,{onAction(CatalogAction.Compare(true))},label={Text("So sánh giá")},enabled=!state.refreshing)
                    }
                }
                if(!state.compare) item {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        FilterChip(state.filter.retailer==null,{onAction(CatalogAction.Retailer(null))},label={Text("Tất cả nơi mua")})
                        plan?.selections?.mapNotNull {it.retailerId}?.distinct()?.forEach { id ->
                            FilterChip(state.filter.retailer==id,{onAction(CatalogAction.Retailer(id))},label={Text(retailerName(id,references))})
                        }
                    }
                }
                item {
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                        FilterChip(state.filter.category==null,{onAction(CatalogAction.Category(null))},label={Text("Tất cả nhóm hàng")})
                        plan?.categoryIds?.forEach {id -> FilterChip(state.filter.category==id,{onAction(CatalogAction.Category(id))},label={Text(references.categories.firstOrNull {it.id==id}?.name ?: "Nhóm hàng đã chọn")}) }
                    }
                }
                if(!state.compare) item {
                    FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(4.dp)) {
                        TextButton({onAction(CatalogAction.Filters(true))}) { Text(sortLabel(state.filter.sort)) }
                        // The server only refreshes a Plan that is still being edited.
                        if(pickTitle==null) TextButton({onAction(CatalogAction.Refresh)},enabled=!state.refreshing && state.retrySeconds==0) {
                            Text(when { state.refreshing -> "Đang cập nhật…";state.retrySeconds>0 -> "Thử lại sau ${state.retrySeconds}s";state.pending!=null -> "Thử cập nhật lại";else -> "Cập nhật sản phẩm" })
                        }
                        if(pickTitle==null && plan!=null && plan.status!=PlanState.DRAFT) TextButton(onSuggest,enabled=!state.refreshing && state.adding==null) { Text("Gợi ý món") }
                    }
                }
                if(state.loading || state.refreshing) item {
                    Column(verticalArrangement=Arrangement.spacedBy(8.dp)) { LinearProgressIndicator(Modifier.fillMaxWidth());Text("Đang tải sản phẩm…",style=MaterialTheme.typography.bodyMedium) }
                }
                state.error?.let { error -> item { CatalogNotice(error,true);TextButton({onAction(CatalogAction.Reload)}) { Text("Tải lại danh sách") } } }
                state.message?.let { message -> item { CatalogNotice(message) } }
                if(state.compare) {
                    item { CatalogNotice("Chỉ ghép sản phẩm có tên giống hệt nhau, có thể khác khối lượng. Hãy xem kỹ tên trước khi chọn.") }
                    if(state.groups.isEmpty() && !state.loading && state.error==null) item { CatalogNotice("Chưa có sản phẩm nào trùng tên giữa các nơi mua. Thử từ khóa khác hoặc xem theo nơi mua.") }
                    items(state.groups,key={"group-${it.offers.first().ref.id}"}) { group ->
                        ComparisonCard(group,references,state.adding,state.adding==null,{ offer -> pickTitle==null && state.plan?.items?.any {it.productId==offer.product?.id}==true },{onAction(CatalogAction.Add(it))})
                    }
                }
                if(!state.compare && state.status=="PARTIAL") item { CatalogNotice("Một phần dữ liệu chưa đầy đủ. Những sản phẩm đã tải vẫn được hiển thị.") }
                if(!state.compare) state.warnings.distinctBy {it.code}.take(3).forEach {w -> item(key="warning-${w.code}") { CatalogNotice(w.message) } }
                if(!state.compare && state.items.isEmpty() && !state.loading && !state.refreshing) item {
                    Surface(shape=RoundedCornerShape(20.dp),color=colors.surfaceContainerLowest) {
                        Column(Modifier.fillMaxWidth().padding(24.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                            Text(if(state.status=="FAILED") "Chưa tải được sản phẩm" else "Chưa có sản phẩm phù hợp",style=MaterialTheme.typography.titleLarge)
                            Text("Bạn có thể thay đổi tìm kiếm, bộ lọc hoặc cập nhật dữ liệu. Kế hoạch vẫn được giữ.",color=colors.onSurfaceVariant)
                            if(plan!=null && plan.status!=PlanState.DRAFT && pickTitle==null) OutlinedButton(onAddCustom,Modifier.fillMaxWidth()) { Text("Tự nhập món này") }
                        }
                    }
                }
                val grouped=state.items.groupBy {it.retailerId}
                grouped.forEach { (id,offers) ->
                    item(key="retailer-$id") {
                        Column(verticalArrangement=Arrangement.spacedBy(4.dp)) {
                            Text(retailerName(id,references),style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.SemiBold)
                            val scopeLabel=if(offers.any {it.warnings.any {w->w.code=="STORE_PRICE_SCOPE_UNVERIFIED"}}) "Phạm vi giá cần xác minh" else "Giá theo chuỗi"
                            Text("${offers.size} sản phẩm đã tải · $scopeLabel",style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant)
                        }
                    }
                    items(offers,key={"${it.ref.kind}:${it.ref.id}"}) { offer ->
                        val added=pickTitle==null && offer.product?.id?.let { id -> state.plan?.items?.any {it.productId==id} }==true
                        ProductCard(offer,added,state.adding==offer.ref,state.adding==null && !state.refreshing,{onAction(CatalogAction.Add(offer))},imageContent)
                    }
                }
                if(!state.compare) state.retailers.filter {it.status in setOf("FAILED","EMPTY")}.forEach {r -> item(key="source-${r.id}") {
                    CatalogNotice("${retailerName(r.id,references)}: ${if(r.status=="EMPTY") "chưa có sản phẩm phù hợp" else "chưa cập nhật được dữ liệu"}.")
                } }
                if(state.nextCursor!=null) item { OutlinedButton({onAction(CatalogAction.More)},Modifier.fillMaxWidth(),enabled=!state.loading && !state.refreshing) { Text("Tải thêm sản phẩm") } }
            }
            val items=state.plan?.items.orEmpty()
            if(plan!=null && items.isNotEmpty() && pickTitle==null) Surface(shadowElevation=3.dp,color=colors.surface) {
                Row(Modifier.fillMaxWidth().padding(horizontal=16.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text("${items.size} món đã chọn",style=MaterialTheme.typography.labelLarge)
                        Text(planMoney(plan.budgetSummary.selectedTotal.amount.toPlainString(),plan.budget.currency)+if(plan.budgetSummary.complete) "" else " · thiếu giá",
                            style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Bold,color=if(plan.budgetSummary.remainingBudget.amount.signum()<0) colors.error else colors.primary)
                    }
                    Button(onOpenList,shape=RoundedCornerShape(14.dp)) {
                        Text("Xem danh sách");Spacer(Modifier.width(6.dp));Icon(painterResource(R.drawable.ic_auth_arrow_forward),null,Modifier.size(18.dp))
                    }
                }
            }
        }
    }
    RaiseDialog(state,references,onAction)
    if(state.filtersOpen) AlertDialog(onDismissRequest={onAction(CatalogAction.Filters(false))},title={Text("Bộ lọc sản phẩm")},text={
        Column(Modifier.heightIn(max=480.dp).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(8.dp)) {
            Text("Sắp xếp",style=MaterialTheme.typography.titleMedium)
            for(sort in listOf("RELEVANCE","PRICE_ASC","PRICE_DESC")) FilterChip(state.filter.sort==sort,{onAction(CatalogAction.Sort(sort))},label={Text(sortLabel(sort))})
            Text("Thương hiệu",style=MaterialTheme.typography.titleMedium)
            FilterChip(state.filter.brand==null,{onAction(CatalogAction.Brand(null))},label={Text("Tất cả thương hiệu")})
            state.brands.forEach {brand -> FilterChip(state.filter.brand==brand.id,{onAction(CatalogAction.Brand(brand.id))},label={Text(brand.name)}) }
            if(state.brandsLoading) CircularProgressIndicator(Modifier.size(24.dp))
            if(state.brandCursor!=null) TextButton({onAction(CatalogAction.MoreBrands)},enabled=!state.brandsLoading) {Text("Thêm thương hiệu")}
        }
    },confirmButton={TextButton({onAction(CatalogAction.Filters(false))}) {Text("Xong")} })
}

/** LIST-01: shared by the catalog and the User's own store. */
@Composable internal fun RaiseDialog(state: CatalogUiState,references: PlanUiState,onAction: (CatalogAction)->Unit) {
    val raise=state.raise ?: return
    val item=raise.item;val offer=item.selectedPriceSnapshot
    AlertDialog(onDismissRequest={onAction(CatalogAction.CancelRaise)},title={Text("Món này đã có trong danh sách")},
        text={ Text("${offer?.product?.name ?: item.customName.orEmpty()} đang có ${item.quantity.value} ${item.unit}"+
            (offer?.let { " từ ${retailerName(it.retailerId ?: it.storeId,references)}, ${catalogPrice(it)}" } ?: "")+". Tăng lên ${raise.to} và giữ nơi mua, giá đã chọn?") },
        dismissButton={TextButton({onAction(CatalogAction.CancelRaise)}) {Text("Không")}},
        confirmButton={TextButton({onAction(CatalogAction.ConfirmRaise)}) {Text("Tăng lên ${raise.to}")}})
}
@Composable private fun ProductCard(offer: Offer,added: Boolean,adding: Boolean,enabled: Boolean,onAdd: ()->Unit,imageContent: @Composable (Offer,Modifier)->Unit) {
    val colors=MaterialTheme.colorScheme
    val name=offer.product?.name ?: "Sản phẩm"
    Surface(shape=RoundedCornerShape(16.dp),color=colors.surfaceContainerLowest) {
        Row(Modifier.fillMaxWidth().padding(14.dp),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.CenterVertically) {
            imageContent(offer,Modifier.size(68.dp).clip(RoundedCornerShape(12.dp)))
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                Text(name,style=MaterialTheme.typography.titleSmall,maxLines=3,overflow=TextOverflow.Ellipsis)
                Text(listOfNotNull(offer.product?.brandName,offer.product?.packageLabel ?: offer.product?.unit).joinToString(" · "),style=MaterialTheme.typography.bodySmall,color=colors.onSurfaceVariant,maxLines=2,overflow=TextOverflow.Ellipsis)
                FlowRow(horizontalArrangement=Arrangement.spacedBy(8.dp),verticalArrangement=Arrangement.spacedBy(2.dp)) {
                    Text(catalogPrice(offer),style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.Bold,color=if(offer.price==null || offer.freshness=="EXPIRED") colors.onSurfaceVariant else colors.primary)
                    salePercent(offer)?.let { percent ->
                        Text(planMoney(offer.listPrice!!.amount.toPlainString(),offer.listPrice.currency),style=MaterialTheme.typography.bodySmall,
                            color=colors.onSurfaceVariant,textDecoration=TextDecoration.LineThrough)
                        Surface(shape=RoundedCornerShape(6.dp),color=colors.errorContainer) {
                            Text("-$percent%",Modifier.padding(horizontal=6.dp,vertical=2.dp),style=MaterialTheme.typography.labelSmall,fontWeight=FontWeight.Bold,color=colors.onErrorContainer)
                        }
                    }
                }
                Text(freshnessLabel(offer.freshness),style=MaterialTheme.typography.labelSmall,color=if(offer.freshness=="EXPIRED") colors.error else colors.onSurfaceVariant)
                if(offer.price!=null) Text(priceSource(offer),style=MaterialTheme.typography.labelSmall,color=colors.onSurfaceVariant)
            }
            AddButton(name,added,adding,enabled,onAdd)
        }
    }
}
@Composable private fun AddButton(name: String,added: Boolean,adding: Boolean,enabled: Boolean,onAdd: ()->Unit) = when {
    adding -> CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp))
    added -> IconButton(onAdd,Modifier.semantics { onClick("Tăng số lượng",null) },enabled=enabled) { Icon(painterResource(R.drawable.ic_auth_check),"Đã thêm $name vào danh sách",Modifier.size(24.dp),tint=MaterialTheme.colorScheme.primary) }
    else -> FilledTonalIconButton(onAdd,enabled=enabled) { Icon(painterResource(R.drawable.ic_cart_add),"Thêm $name vào giỏ hàng",Modifier.size(22.dp)) }
}
/** COMPARE-01: one product across chains, best usable price first (server order). Every offer keeps its own full name for checking. */
@Composable private fun ComparisonCard(group: ComparisonGroup,references: PlanUiState,adding: OfferRef?,enabled: Boolean,added: (Offer)->Boolean,onAdd: (Offer)->Unit) {
    val colors=MaterialTheme.colorScheme
    Surface(shape=RoundedCornerShape(16.dp),color=colors.surfaceContainerLowest) {
        Column(Modifier.fillMaxWidth().padding(14.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
            Text(group.name,style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
            if(group.equivalent) Text("Tương đương, cần xác nhận",style=MaterialTheme.typography.labelMedium,color=colors.tertiary)
            group.offers.forEach { offer ->
                val name=offer.product?.name ?: group.name
                HorizontalDivider()
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                        Text(retailerName(offer.retailerId,references)+if(offer.ref.id==group.cheapestId) " · Rẻ nhất" else "",style=MaterialTheme.typography.titleSmall,
                            color=if(offer.ref.id==group.cheapestId) colors.primary else colors.onSurface)
                        Text(name,style=MaterialTheme.typography.bodySmall)
                        Text((if(offer.price==null) "Chưa có dữ liệu" else catalogPrice(offer))+
                            (offer.unitPrice?.let { " · ${planMoney(it.amount.toPlainString(),it.currency)}/${if(group.unit=="l") "lít" else group.unit}" } ?: ""),
                            style=MaterialTheme.typography.titleSmall,color=if(offer.price==null || offer.freshness=="EXPIRED") colors.onSurfaceVariant else colors.primary)
                        offer.promotion?.let { Text(it,style=MaterialTheme.typography.labelSmall) }
                        Text(priceMeta(offer),style=MaterialTheme.typography.labelSmall,color=if(offer.freshness=="EXPIRED") colors.error else colors.onSurfaceVariant)
                    }
                    if(offer.stockStatus=="OUT_OF_STOCK") Text("Hết hàng",style=MaterialTheme.typography.labelMedium,color=colors.error)
                    else AddButton(name,added(offer),adding==offer.ref,enabled) { onAdd(offer) }
                }
            }
        }
    }
}
/** Discount from the provider's list price; shown only when both prices are known and the sale is at least 1%. */
internal fun salePercent(offer: Offer): Int? {
    val price=offer.price?.amount ?: return null;val list=offer.listPrice?.amount ?: return null
    if(list.signum()<=0 || list<=price || offer.listPrice.currency!=offer.price.currency) return null
    return list.subtract(price).multiply(BigDecimal(100)).divide(list,0,RoundingMode.HALF_UP).toInt().takeIf {it>0}
}
@Composable private fun CatalogImage(offer: Offer,modifier: Modifier) {
    Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerLow),contentAlignment=Alignment.Center) {
        Icon(painterResource(R.drawable.ic_plan_category),null,Modifier.size(28.dp),tint=MaterialTheme.colorScheme.outline)
        val url=offer.product?.imageUrl?.takeIf {it.startsWith("https://")}
        if(url!=null) AsyncImage(model=url,contentDescription=null,modifier=Modifier.fillMaxSize(),contentScale=ContentScale.Fit)
    }
}
@Composable private fun CatalogNotice(text: String,error: Boolean=false) {
    val colors=MaterialTheme.colorScheme
    Surface(color=if(error) colors.errorContainer else colors.secondaryContainer,shape=RoundedCornerShape(12.dp)) {
        Text(text,Modifier.fillMaxWidth().padding(12.dp),style=MaterialTheme.typography.bodySmall,color=if(error) colors.onErrorContainer else colors.onSecondaryContainer)
    }
}
private fun retailerName(id: String?,references: PlanUiState)=references.placeNamed(id) ?: "Nơi mua đã chọn"
/** PRICE-01: when the price was seen, what it applies to and where it came from. */
internal fun priceSource(offer: Offer): String = listOfNotNull(offer.observedAt?.let { "Ghi nhận ${sessionTime(it)}" },
    when(offer.priceScope) { "STORE" -> "giá tại chi nhánh";"USER_ENTERED" -> "giá bạn nhập";else -> "giá theo chuỗi" },
    offer.source?.takeIf { it!="USER" }?.let { "nguồn ${it.substringAfter("://").substringBefore('/').removePrefix("www.")}" }).joinToString(" · ")
internal fun priceMeta(offer: Offer): String = if(offer.price==null) freshnessLabel(offer.freshness) else "${freshnessLabel(offer.freshness)} · ${priceSource(offer)}"
private fun sortLabel(sort: String)=when(sort) {"PRICE_ASC"->"Giá tăng dần";"PRICE_DESC"->"Giá giảm dần";else->"Phù hợp nhất"}
private fun freshnessLabel(value: String)=when(value) {"FRESH"->"Giá mới trong 24 giờ";"STALE"->"Giá đã cũ · kiểm tra lại";"EXPIRED"->"Giá hết hiệu lực";else->"Chưa xác định độ mới"}
private fun catalogPrice(offer: Offer)=offer.price?.let {planMoney(it.amount.toPlainString(),it.currency)} ?: "Chưa xác nhận giá"
