package com.toked.smartshopping.backend

import com.toked.smartshopping.backend.map.*
import com.toked.smartshopping.backend.shopping.*
import org.junit.Test
import java.math.BigDecimal
import kotlin.test.*

/** COMPARE-02 and OPTIMIZE-01/02 rules without database or network. */
class OptimizerTest {
    private val places = listOf("A", "B", "C").map { Selection(it) }
    private val money = MoneyRules()
    private fun offer(product: String, place: String, price: String?, freshness: Freshness = Freshness.FRESH) = Offer(OfferRef(OfferKind.CATALOG, "$product@$place"), "v1",
        Product("$product@$place", product, "food", "gói", "1"), retailer_id = place, price = price, currency = "VND", source = "T", observed_at = "2026-12-20T00:00:00Z", price_scope = PriceScope.RETAILER, freshness = freshness)
    /** The first offer is the chosen one. */
    private fun item(name: String, priority: Priority, quantity: String, vararg offers: Offer) = PricedItem(ShoppingItem(name, offers.first().product!!.id, null, offers.first().ref, quantity, "gói", priority,
        offers.first(), money.subtotal(offers.first().price, quantity, "VND")), BigDecimal.ONE, offers.drop(1))
    private fun options(budget: String, mode: String, items: List<PricedItem>, travel: Map<Set<String>, Leg> = emptyMap(), stores: Int = 3) =
        Optimizer(items, places, stores, budget, "VND", money, travel).options(mode)
    private fun OptimizationOption.did() = actions.map { "${it.kind} ${it.item_id}" + (it.quantity?.let { q -> " $q" } ?: it.offer_ref?.let { r -> " ${r.id}" } ?: "") }

    @Test fun incompleteBasketsHaveNoTotal() {
        val items = listOf(item("rice", Priority.ESSENTIAL, "2", offer("rice", "A", "100"), offer("rice", "B", "80")), item("salt", Priority.OPTIONAL, "1", offer("salt", "A", "10"), offer("salt", "B", "1", Freshness.EXPIRED)))
        val (a, b, c) = baskets(items, places, "VND", money)
        assertEquals("210" to "210", a.known_subtotal to a.total); assertTrue(a.is_complete)
        assertEquals("160" to null, b.known_subtotal to b.total); assertEquals(BasketCoverage(1, 2), b.coverage); assertEquals(listOf("salt"), b.missing_item_ids)
        assertEquals("0" to null, c.known_subtotal to c.total); assertEquals(2, c.missing_item_ids.size)
    }
    @Test fun cheaperPlacesAreEnoughBeforeAnythingIsCut() {
        val items = listOf(item("rice", Priority.ESSENTIAL, "1", offer("rice", "A", "100"), offer("rice", "B", "80")), item("snack", Priority.OPTIONAL, "1", offer("snack", "A", "10"), offer("snack", "B", "10")),
            item("salt", Priority.ESSENTIAL, "1", offer("salt", "A", "5")))
        val best = options("100", "CHEAPEST", items).first()
        assertEquals(listOf("REALLOCATE_STORE rice rice@B"), best.did(), "an equal price stays where the User chose it")
        assertTrue(best.actions.single().requires_essential_confirmation, "an Essential item only changes after an explicit confirmation")
        assertEquals("95" to "20", best.budget_summary.selected_total to best.savings)
    }
    @Test fun cutsFollowUc16AndStopWhenTheBudgetIsMet() {
        fun list() = listOf(item("rice", Priority.ESSENTIAL, "3", offer("rice", "A", "100")), item("milk", Priority.RECOMMENDED, "4", offer("milk", "A", "20")),
            item("snack", Priority.OPTIONAL, "1", offer("snack", "A", "15")), item("candy", Priority.OPTIONAL, "1", offer("candy", "A", "40")))
        fun did(budget: String) = options(budget, "CHEAPEST", list()).single().did()
        assertEquals(listOf("REMOVE_ITEM snack"), did("425"), "the smallest Optional item that is enough")
        assertEquals(listOf("REMOVE_ITEM snack", "REMOVE_ITEM candy", "REDUCE_QUANTITY milk 3"), did("361").sortedBy { it != "REMOVE_ITEM snack" })
        assertEquals(listOf("REMOVE_ITEM snack", "REMOVE_ITEM candy", "REDUCE_QUANTITY milk 1"), did("320"), "at least one is left")
        assertEquals(listOf("REMOVE_ITEM snack", "REMOVE_ITEM candy", "REMOVE_ITEM milk"), did("310"))
        val short = options("250", "CHEAPEST", list()).single()
        assertEquals("50", short.budget_summary.over_budget_amount, "Essential quantities stay and the missing money is reported"); assertEquals("300", short.allocations.single().subtotal)
        assertTrue(options("500", "CHEAPEST", list()).isEmpty(), "nothing to improve")
    }
    @Test fun itemsWithoutAUsablePriceAreNeverTouched() {
        val items = listOf(item("old", Priority.OPTIONAL, "5", offer("old", "A", "100", Freshness.EXPIRED), offer("old", "B", "1")), item("unknown", Priority.OPTIONAL, "1", offer("unknown", "A", null)),
            item("tea", Priority.OPTIONAL, "1", offer("tea", "A", "30")))
        val optimizer = Optimizer(items, places, 3, "100", "VND", money)
        assertEquals(listOf("old", "unknown"), optimizer.untouched); assertEquals(listOf("REMOVE_ITEM tea"), optimizer.options("CHEAPEST").single().did())
    }
    @Test fun modesRankByMoneyStopsAndConvertedCost() {
        // Split A+B = 150k in 40 minutes; everything at A = 165k in 10 minutes; everything at B = 170k in 5 minutes.
        val items = listOf(item("rice", Priority.ESSENTIAL, "1", offer("rice", "A", "100000"), offer("rice", "B", "120000")), item("tea", Priority.RECOMMENDED, "1", offer("tea", "C", "90000"), offer("tea", "A", "65000"), offer("tea", "B", "50000")))
        val travel = mapOf(setOf("A") to Leg(1.0, 600.0), setOf("B") to Leg(1.0, 300.0), setOf("A", "B") to Leg(1.0, 2400.0), setOf("A", "C") to Leg(1.0, 2400.0), setOf("B", "C") to Leg(1.0, 2400.0))
        fun first(mode: String, with: Map<Set<String>, Leg> = travel) = options("500000", mode, items, with).first()
        assertEquals("150000", first("CHEAPEST").budget_summary.selected_total); assertEquals(2, first("CHEAPEST").store_count)
        assertEquals("170000" to 300.0, first("CONVENIENT").let { it.budget_summary.selected_total to it.duration_seconds })
        assertEquals("165000", first("CONVENIENT", emptyMap()).budget_summary.selected_total, "without times the cheaper single stop wins"); assertNull(first("CONVENIENT", emptyMap()).duration_seconds)
        // 150k + 40k + 20k = 210k; 165k + 10k + 10k = 185k; 170k + 5k + 10k = 185k, so the lower total wins the tie.
        assertEquals("165000", first("BALANCED").budget_summary.selected_total)
        assertTrue(first("BALANCED").assumptions.any { "10.000" in it }, "the weights are shown")
        assertTrue(options("500000", "CHEAPEST", items, travel, stores = 1).all { it.store_count == 1 })
    }
    @Test fun twoItemsNeverMoveOntoTheSameProduct() {
        val shared = offer("tea", "B", "10")
        val items = listOf(item("green", Priority.ESSENTIAL, "1", offer("green", "A", "50"), shared), item("black", Priority.ESSENTIAL, "1", offer("black", "A", "50"), shared))
        assertEquals(listOf("REALLOCATE_STORE green tea@B"), options("500", "CHEAPEST", items).first().did())
    }
}
