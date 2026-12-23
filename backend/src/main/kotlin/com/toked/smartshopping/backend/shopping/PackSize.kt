package com.toked.smartshopping.backend.shopping

import java.math.BigDecimal
import java.math.RoundingMode
import java.text.Normalizer
import java.time.Duration
import java.time.Instant

/** 15.3: a price observed 7 days ago or earlier is not compared or called cheapest. */
internal val PRICE_LIFETIME: Duration = Duration.ofDays(7)

/** PRICE-01. Freshness is stored when the catalog is imported, so expiry has to be decided when the offer is read. */
internal fun Offer.expireAt(now: Instant): Offer {
    if (price == null || freshness == Freshness.UNKNOWN) return this
    val observed = observed_at?.let { try { Instant.parse(it) } catch (_: java.time.format.DateTimeParseException) { null } } ?: return this
    return if (observed > now.minus(PRICE_LIFETIME)) this else copy(freshness = Freshness.EXPIRED)
}
internal val Offer.comparable get() = price != null && freshness != Freshness.EXPIRED && stock_status != StockStatus.OUT_OF_STOCK

/** `unit` is kg or l. */
internal data class PackSize(val amount: BigDecimal, val unit: String)

// Same pattern as shopping_match_key in V16, which removes exactly these sizes from the name.
private val SIZE = Regex("\\b([0-9]+(?:[.,][0-9]+)?)\\s*(kg|gram|gr|g|ml|lit|l)\\b")
private val MULTIPACK = Regex("\\b(loc|thung|combo|set|ket|x\\s*[0-9]+|[0-9]+\\s*x)\\b")
private fun plain(text: String) = Normalizer.normalize(text, Normalizer.Form.NFKD).replace(Regex("\\p{Mn}+"), "").replace('Đ', 'd').replace('đ', 'd').lowercase()

/** Sizes written in a product name, or in its package label when the name has none. */
internal fun packSizes(product: Product): List<PackSize> = sizes(plain(product.name)).ifEmpty { sizes(plain(product.package_label.orEmpty())) }
/** The same goods whatever the chain: the words of shopping_match_key plus the sizes. */
internal fun goods(product: Product): Pair<String, List<PackSize>> = SIZE.replace(plain(product.name), " ").replace(Regex("[^a-z0-9]+"), " ").trim() to packSizes(product)
private fun sizes(text: String) = SIZE.findAll(text).map { match ->
    val (digits, unit) = match.destructured
    val small = unit !in setOf("kg", "l", "lit")
    // "1.000g" is a Vietnamese thousands separator; "1.250kg" is a decimal.
    val number = if (small && digits.matches(Regex("[0-9]{1,3}[.,][0-9]{3}"))) digits.filter(Char::isDigit) else digits.replace(',', '.')
    val amount = number.toBigDecimal().let { if (small) it.movePointLeft(3) else it }
    PackSize(amount.stripTrailingZeros(), if (unit.startsWith("k") || unit.startsWith("g")) "kg" else "l")
}.filter { it.amount.signum() > 0 }.toList()

/** One plain size only: a multipack ("lốc 4 hộp 180ml") would give a wrong price per litre. */
private fun singleSize(product: Product): PackSize? =
    packSizes(product).singleOrNull()?.takeIf { !MULTIPACK.containsMatchIn(plain(product.name)) }

/** COMPARE-01 group for products whose names match. Expired and unavailable offers stay visible, last and never cheapest. */
internal fun comparisonGroup(offers: List<Offer>): ComparisonGroup {
    val sizes = offers.associateWith { it.product?.let(::singleSize) }
    val unit = sizes.values.map { it?.unit }.distinct().singleOrNull()
    val priced = offers.map { offer ->
        val size = sizes.getValue(offer)
        if (unit == null || size == null || !offer.comparable) offer
        else offer.copy(unit_price = offer.price!!.toBigDecimal().divide(size.amount, 0, RoundingMode.HALF_UP).toPlainString())
    }
    // Without a common unit, prices are only comparable when every name states the same size.
    val rankable = unit != null || offers.map { o -> o.product?.let(::packSizes) }.distinct().size == 1
    val sorted = priced.sortedWith(compareBy<Offer> { !it.comparable }.thenBy(nullsLast()) { (it.unit_price ?: it.price)?.toBigDecimal() }.thenBy { it.ref.id })
    val exact = offers.map { it.product?.id }.distinct().size == 1
    return ComparisonGroup(sorted.first().product!!, sorted, if (exact) "EXACT" else "EQUIVALENT", null, !exact, unit,
        sorted.first().takeIf { rankable && sorted.count { o -> o.comparable } > 1 }?.ref?.id)
}
