package com.toked.smartshopping.backend.shopping

import com.toked.smartshopping.backend.map.Leg
import java.math.BigDecimal
import java.math.RoundingMode

/** The item with its current price; `offers` are the same goods (same name and size) elsewhere, all with a price that may be used. */
internal data class PricedItem(val item: ShoppingItem, val step: BigDecimal, val offers: List<Offer>)

/** One place to buy from: a chain, one of its branches, or the User's own Store. */
internal val Selection.key: String get() = store_id ?: retailer_id!!
/** A branch also sells at its chain's retailer-wide prices. */
internal fun Selection.covers(offer: Offer): Boolean =
    if (store_id != null) store_id == offer.store_id || (offer.store_id == null && retailer_id != null && retailer_id == offer.retailer_id)
    else retailer_id != null && retailer_id == offer.retailer_id
internal fun List<Selection>.placeOf(offer: Offer): String? = firstOrNull { it.covers(offer) }?.key ?: offer.store_id ?: offer.retailer_id

private val Offer.amount: BigDecimal get() = price!!.toBigDecimal()

/** API-COMPARE-02 (BR-37): a basket without a price for every item has no total. */
internal fun baskets(items: List<PricedItem>, places: List<Selection>, currency: String, money: MoneyRules): List<Basket> = places.map { place ->
    val allocations = items.mapNotNull { priced ->
        (listOfNotNull(priced.item.selected_price_snapshot) + priced.offers).filter { it.comparable && place.covers(it) }.minByOrNull { it.amount }
            ?.let { allocation(priced.item, it, priced.item.quantity, currency, money) }
    }
    val subtotal = money.total(currency, allocations.map { it.subtotal })
    val missing = items.map { it.item.id } - allocations.map { it.item_id }.toSet()
    Basket(place, subtotal, subtotal.takeIf { missing.isEmpty() }, missing.isEmpty(), BasketCoverage(allocations.size, items.size), missing, allocations)
}
private fun allocation(item: ShoppingItem, offer: Offer?, quantity: String, currency: String, money: MoneyRules) =
    Allocation(item.id, offer?.ref, offer?.store_id, offer?.retailer_id, quantity, offer, money.subtotal(offer?.price, quantity, currency))

/**
 * OPTIMIZE-01/02. Every set of places is tried (three at most, so seven sets), each item at its lowest usable price in the set.
 * If that is still over budget, UC-16 cuts follow in order and stop as soon as the budget is met: remove Optional, reduce quantity,
 * remove Recommended. Essential items are never removed or reduced, and an item without a usable price is never touched (BR-27, BR-41-43).
 */
internal class Optimizer(private val items: List<PricedItem>, private val places: List<Selection>, private val maxStores: Int, private val budget: String,
    private val currency: String, private val money: MoneyRules, private val travel: Map<Set<String>, Leg> = emptyMap()) {

    /** `price` is null for an item that has to stay as it is. */
    private data class Line(val source: PricedItem, val offer: Offer?, val quantity: BigDecimal, val place: String?, val price: BigDecimal?) {
        val cost: BigDecimal get() = price?.multiply(quantity) ?: BigDecimal.ZERO
        val priority get() = source.item.priority
    }
    private class Draft(val lines: List<Line>, val summary: BudgetSummary, val cuts: Int, val stores: Int, val leg: Leg?) {
        val over = summary.over_budget_amount.toBigDecimal()
        val total = summary.selected_total.toBigDecimal()
    }

    /** Own offers that may not be compared, or that are outside the Plan's places with nothing to replace them. */
    private fun fixed(priced: PricedItem): Boolean = priced.item.selected_price_snapshot.let { own ->
        own?.comparable != true || (priced.offers.isEmpty() && places.none { it.covers(own) })
    }
    val untouched: List<String> get() = items.filter(::fixed).map { it.item.id }

    private fun line(priced: PricedItem, offer: Offer?, within: List<Selection>, fixed: Boolean) =
        Line(priced, offer, priced.item.quantity.toBigDecimal(), offer?.let(within::placeOf), if (fixed) null else offer!!.amount)

    /** Lowest prices inside `within`, or null when a movable item is not sold there. */
    private fun cheapest(within: List<Selection>): List<Line>? {
        // A list never holds the same product twice, so an item cannot move onto another item's product.
        val taken = items.mapNotNull { it.item.product_id }.toMutableSet()
        return items.map { priced ->
            val own = priced.item.selected_price_snapshot
            if (fixed(priced)) return@map line(priced, own, places, true)
            val offer = (listOf(own!!) + priced.offers.filter { it.product!!.id == priced.item.product_id || it.product.id !in taken })
                .filter { offer -> within.any { it.covers(offer) } }.minByOrNull { it.amount } ?: return null
            offer.product?.let { taken += it.id }
            line(priced, offer, within, false)
        }
    }

    private fun summary(lines: List<Line>) = money.summary(budget, currency,
        lines.map { it.source.item.id to money.subtotal(it.offer?.price, it.quantity.stripTrailingZeros().toPlainString(), currency) })
    private fun over(lines: List<Line>) = summary(lines).over_budget_amount.toBigDecimal()

    private fun remove(lines: List<Line>, priority: Priority): List<Line> {
        var left = lines
        while (true) {
            val over = over(left); if (over.signum() <= 0) return left
            val choices = left.filter { it.priority == priority && it.cost.signum() > 0 }
            // The cheapest single item that is enough, otherwise the most expensive one, so few items are lost.
            left = left - (choices.filter { it.cost >= over }.minByOrNull { it.cost } ?: choices.maxByOrNull { it.cost } ?: return left)
        }
    }
    private fun reduce(lines: List<Line>): List<Line> {
        var left = lines
        for (line in lines.filter { it.priority != Priority.ESSENTIAL && it.cost.signum() > 0 }.sortedByDescending { it.cost }) {
            val over = over(left); if (over.signum() <= 0) return left
            val step = line.source.step
            val least = BigDecimal.ONE.divide(step, 0, RoundingMode.CEILING).multiply(step)
            val most = (line.quantity - least).divideToIntegralValue(step)
            if (most.signum() <= 0) continue
            fun lower(steps: BigDecimal) = left.map { if (it === line) it.copy(quantity = line.quantity - steps.min(most).multiply(step)) else it }
            val steps = over.divide(line.price!!.multiply(step), 0, RoundingMode.CEILING)
            // Rounding a fractional quantity's subtotal can leave the last unit of money over budget.
            left = lower(steps).let { if (over(it).signum() > 0) lower(steps + BigDecimal.ONE) else it }
        }
        return left
    }
    private fun draft(lines: List<Line>): Draft {
        val stores = lines.mapNotNull { it.place }.toSet()
        val cuts = items.size - lines.size + lines.count { it.quantity.compareTo(it.source.item.quantity.toBigDecimal()) != 0 }
        return Draft(lines, summary(lines), cuts, stores.size, travel[stores])
    }

    /** Best first, at most three. Only options that beat the list as it is; empty when there is none. */
    fun options(mode: String): List<OptimizationOption> {
        val current = draft(items.map { line(it, it.item.selected_price_snapshot, places, fixed(it)) })
        val drafts = (1 until (1 shl places.size)).mapNotNull { mask -> cheapest(places.filterIndexed { i, _ -> mask shr i and 1 == 1 }) }
            .map { remove(reduce(remove(it, Priority.OPTIONAL)), Priority.RECOMMENDED) }.filter { it.isNotEmpty() }.map(::draft).filter { it.stores <= maxStores }
        // A time known for only some options would favour the ones without it.
        val timed = (drafts + current).all { it.leg != null }
        fun minutes(draft: Draft) = if (timed) BigDecimal(draft.leg!!.durationSeconds / 60).setScale(0, RoundingMode.HALF_UP) else BigDecimal.ZERO
        val overFirst = compareBy<Draft> { it.over }
        val order = when (mode) {
            "CONVENIENT" -> overFirst.thenBy { it.stores }.thenBy(::minutes).thenBy { it.cuts }.thenBy { it.total }
            "BALANCED" -> overFirst.thenBy { it.cuts }.thenBy { it.total + minutes(it) * MINUTE + BigDecimal(it.stores) * STOP }.thenBy { it.total }
            else -> overFirst.thenBy { it.cuts }.thenBy { it.total }.thenBy { it.stores }
        }
        return drafts.filter { order.compare(it, current) < 0 }.sortedWith(order).distinctBy { d -> d.lines.map { Triple(it.source.item.id, it.offer?.ref, it.quantity) } }.take(3)
            .mapIndexed { index, d ->
                OptimizationOption("option-${index + 1}", mode, index + 1, actions(d), d.lines.map { allocation(it.source.item, it.offer, it.quantity.stripTrailingZeros().toPlainString(), currency, money) },
                    d.summary, (current.total - d.total).toPlainString(), d.stores, d.leg?.distanceMeters, d.leg?.durationSeconds, assumptions(mode, d.leg, timed))
            }
    }
    private fun actions(draft: Draft): List<OptimizationAction> = items.flatMap { priced ->
        val item = priced.item; val own = item.selected_price_snapshot
        val line = draft.lines.find { it.source === priced }
            ?: return@flatMap listOf(OptimizationAction("", ActionKind.REMOVE_ITEM, item.id, null, null, if (item.priority == Priority.OPTIONAL) "Món tùy chọn" else "Món nên mua; các cách khác chưa đủ", false))
        buildList {
            if (line.offer?.ref != own?.ref) {
                val samePlace = places.any { it.covers(own!!) && it.covers(line.offer!!) }
                add(OptimizationAction("", if (samePlace) ActionKind.REPLACE_OFFER else ActionKind.REALLOCATE_STORE, item.id, null, line.offer!!.ref,
                    when { line.offer.amount >= own!!.amount -> "Gom về ít nơi mua hơn"; samePlace -> "Cùng món, giá thấp hơn"; else -> "Nơi này bán rẻ hơn" }, item.priority == Priority.ESSENTIAL))
            }
            if (line.quantity.compareTo(item.quantity.toBigDecimal()) != 0)
                add(OptimizationAction("", ActionKind.REDUCE_QUANTITY, item.id, line.quantity.stripTrailingZeros().toPlainString(), null, "Giảm vừa đủ để về ngân sách", false))
        }
    }.sortedBy { action -> // UC-16 order: losing a Recommended item comes last.
        if (action.kind == ActionKind.REMOVE_ITEM && items.first { it.item.id == action.item_id }.item.priority != Priority.OPTIONAL) ActionKind.entries.size else action.kind.ordinal
    }.mapIndexed { index, action -> action.copy(id = "action-${index + 1}") }

    private fun assumptions(mode: String, leg: Leg?, timed: Boolean) = listOfNotNull(
        "Giá ghi nhận trong 7 ngày gần đây; giá tại cửa hàng có thể khác.",
        if (leg != null) "Thời gian đi là ước lượng bằng xe máy, không tính tình trạng giao thông." else "Chưa có điểm xuất phát hoặc dữ liệu đường đi nên chưa có thời gian đi.",
        "Chưa đủ dữ liệu đường đi nên xếp hạng chưa tính thời gian.".takeIf { !timed && leg != null && mode != "CHEAPEST" },
        "Quy đổi 1 phút = 1.000 ₫ và 1 điểm dừng = 10.000 ₫, chỉ để xếp hạng, không cộng vào tổng tiền.".takeIf { mode == "BALANCED" })

    private companion object {
        // shortcut: weights are in VND, the only currency with catalog prices; make them per currency when another one is added.
        val MINUTE = BigDecimal(1_000); val STOP = BigDecimal(10_000)
    }
}
