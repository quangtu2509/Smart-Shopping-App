package com.toked.smartshopping.backend

import com.toked.smartshopping.backend.shopping.*
import org.junit.Test
import kotlin.test.*

class PackSizeTest {
    private fun offer(id: String, name: String, price: String?, label: String? = null) = Offer(OfferRef(OfferKind.CATALOG, id), "v", Product(id, name, "c", "gói", "1", package_label = label),
        price = price, currency = "VND", price_scope = PriceScope.RETAILER, freshness = Freshness.FRESH)
    private fun sizes(name: String, label: String? = null) = packSizes(offer("x", name, null, label).product!!).map { "${it.amount.toPlainString()}${it.unit}" }

    @Test fun readsSizesInKilogramsAndLitres() {
        assertEquals(listOf("0.3kg"), sizes("Đọt rau lang 300G")); assertEquals(listOf("1.5l"), sizes("Nước suối 1,5 Lít"))
        assertEquals(listOf("1kg"), sizes("Thịt heo 1.000g")); assertEquals(listOf("1.25kg"), sizes("Thịt bò 1.250kg"))
        assertEquals(listOf("0.2kg"), sizes("Xúc xích", "Gói 200g")); assertEquals(emptyList(), sizes("Sữa 2x180ml và 5 gói"))
    }
    @Test fun ranksOnlyComparablePrices() {
        val packs = comparisonGroup(listOf(offer("a", "Lốc 4 hộp sữa 180ml", "30000"), offer("b", "Lốc 4 hộp sữa 110ml", "20000")))
        assertNull(packs.unit_price_unit); assertNull(packs.cheapest_offer_id, "a multipack has no reliable price per litre")
        val same = comparisonGroup(listOf(offer("a", "Bàn chải", "30000"), offer("b", "BÀN CHẢI", "20000"), offer("c", "Bàn chải", null)))
        assertEquals("b", same.cheapest_offer_id); assertEquals(listOf("b", "a", "c"), same.offers.map { it.ref.id })
        assertNull(comparisonGroup(listOf(offer("a", "Bàn chải", "30000"), offer("b", "Bàn chải 1kg", "20000"))).cheapest_offer_id)
    }
}
