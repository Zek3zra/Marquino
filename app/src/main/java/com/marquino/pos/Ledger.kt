package com.marquino.pos

import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.RoundingMode
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal const val PRODUCT = "product"
internal const val STOCK = "stock"
internal const val SALE = "sale"
internal const val EXPENSE = "expense"
internal const val REFUND = "refund"

internal fun json(vararg properties: Pair<String, Any?>) = JSONObject().apply {
    properties.forEach { (key, value) -> put(key, value ?: JSONObject.NULL) }
}

internal fun JSONObject.centsOrNull(key: String): Long? = if (isNull(key)) null else getLong(key)

internal fun JSONArray.objects(): List<JSONObject> = List(length(), ::getJSONObject)

internal fun pesos(cents: Long): String = NumberFormat.getNumberInstance(Locale.US).apply {
    minimumFractionDigits = 2
    maximumFractionDigits = 2
}.format(BigDecimal.valueOf(cents, 2))

internal fun money(cents: Long): String = if (cents < 0) "−₱${pesos(-cents)}" else "₱${pesos(cents)}"

internal fun parseMoney(input: String): Long? {
    val value = input.trim().toBigDecimalOrNull() ?: return null
    if (value < BigDecimal.ZERO || value > BigDecimal("9999999.99") || value.scale() > 2) return null
    return runCatching { value.movePointRight(2).setScale(0, RoundingMode.UNNECESSARY).longValueExact() }
        .getOrNull()
}

private val shopZone = ZoneId.of("Asia/Manila")
private val displayTime = DateTimeFormatter.ofPattern("MMM d, yyyy · h:mm a", Locale.US).withZone(shopZone)

internal fun timeLabel(millis: Long): String = displayTime.format(Instant.ofEpochMilli(millis))
internal fun shopDay(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(shopZone).toLocalDate()

internal data class LedgerEntry(
    val id: String,
    val kind: String,
    val body: JSONObject,
    val time: Long,
)

internal data class Product(
    val id: String,
    val version: String,
    val name: String,
    val category: String,
    val cost: Long?,
    val price: Long,
    val quantity: Long,
)

internal data class SaleLine(
    val productId: String,
    val priceVersion: String,
    val name: String,
    val quantity: Int,
    val price: Long,
    val cost: Long?,
) {
    val total: Long get() = price * quantity

    fun payload() = json(
        "product_id" to productId, "price_version" to priceVersion, "name" to name,
        "quantity" to quantity, "price" to price, "cost" to cost,
    )
}

internal data class Sale(
    val id: String,
    val time: Long,
    val register: String,
    val lines: List<SaleLine>,
    val cash: Long,
    val refundedAt: Long? = null,
    val refundRegister: String? = null,
) {
    val number: String get() = id.replace("-", "").take(16).uppercase(Locale.US)
    val total: Long get() = lines.sumOf { it.total }
    val change: Long get() = cash - total
    val profit: Long? get() = if (lines.any { it.cost == null }) null
        else lines.sumOf { (it.price - requireNotNull(it.cost)) * it.quantity }
}

internal data class Expense(
    val id: String,
    val time: Long,
    val register: String,
    val category: String,
    val note: String,
    val amount: Long,
    val fromDrawer: Boolean,
)

internal data class StockMovement(
    val time: Long,
    val productId: String,
    val quantity: Long,
    val reason: String,
)

internal data class Ledger(
    val products: List<Product> = emptyList(),
    val sales: List<Sale> = emptyList(),
    val expenses: List<Expense> = emptyList(),
    val movements: List<StockMovement> = emptyList(),
) {
    fun totals(date: LocalDate): DayTotals {
        val sold = sales.filter { shopDay(it.time) == date }
        val refunded = sales.filter { it.refundedAt?.let(::shopDay) == date }
        val spending = expenses.filter { shopDay(it.time) == date }
        return DayTotals(
            sales = sold.sumOf { it.total },
            refunds = refunded.sumOf { it.total },
            profit = if ((sold + refunded).any { it.profit == null }) null
                else sold.sumOf { requireNotNull(it.profit) } - refunded.sumOf { requireNotNull(it.profit) },
            expenses = spending.sumOf { it.amount },
        )
    }

    fun drawer(date: LocalDate, register: String): Long =
        sales.filter { it.register == register && shopDay(it.time) == date }.sumOf { it.total } -
            sales.filter { it.refundRegister == register && it.refundedAt?.let(::shopDay) == date }.sumOf { it.total } -
            expenses.filter { it.register == register && it.fromDrawer && shopDay(it.time) == date }.sumOf { it.amount }
}

internal data class DayTotals(val sales: Long, val refunds: Long, val profit: Long?, val expenses: Long)

internal fun projectLedger(entries: List<LedgerEntry>): Ledger {
    val products = linkedMapOf<String, Product>()
    val sales = linkedMapOf<String, Sale>()
    val expenses = mutableListOf<Expense>()
    val movements = mutableListOf<StockMovement>()
    val quantities = mutableMapOf<String, Long>()
    val seen = mutableSetOf<String>()

    fun move(entry: LedgerEntry, id: String, delta: Long, reason: String) {
        if (delta == 0L) return
        quantities[id] = quantities.getOrDefault(id, 0) + delta
        movements += StockMovement(entry.time, id, delta, reason)
    }

    for (entry in entries) {
        if (!seen.add(entry.id)) continue
        val body = entry.body
        when (entry.kind) {
            PRODUCT -> {
                val id = body.getString("product_id")
                products[id] = Product(
                    id, entry.id, body.getString("name"), body.getString("category"),
                    body.centsOrNull("cost"), body.getLong("price"), 0,
                )
            }
            STOCK -> move(entry, body.getString("product_id"), body.getLong("delta"), body.getString("reason"))
            SALE -> {
                val lines = body.getJSONArray("lines").objects().map { line ->
                    SaleLine(
                        line.getString("product_id"), line.getString("price_version"), line.getString("name"),
                        line.getInt("quantity"), line.getLong("price"), line.centsOrNull("cost"),
                    )
                }
                sales[entry.id] = Sale(entry.id, entry.time, body.getString("register"), lines, body.getLong("cash"))
                lines.forEach { move(entry, it.productId, -it.quantity.toLong(), "Sale") }
            }
            EXPENSE -> expenses += Expense(
                entry.id, entry.time, body.getString("register"), body.getString("category"),
                body.getString("note"), body.getLong("amount"), body.getBoolean("from_drawer"),
            )
            REFUND -> {
                val sale = sales[body.getString("sale_id")] ?: continue
                if (sale.refundedAt != null) continue
                sales[sale.id] = sale.copy(refundedAt = entry.time, refundRegister = body.getString("register"))
                if (body.getBoolean("restock")) {
                    sale.lines.forEach { move(entry, it.productId, it.quantity.toLong(), "Refund") }
                }
            }
        }
    }

    return Ledger(
        products.values.map { it.copy(quantity = quantities.getOrDefault(it.id, 0)) }
            .sortedBy { it.name.lowercase(Locale.US) },
        sales.values.sortedByDescending { it.time },
        expenses.sortedByDescending { it.time },
        movements.sortedByDescending { it.time },
    )
}
