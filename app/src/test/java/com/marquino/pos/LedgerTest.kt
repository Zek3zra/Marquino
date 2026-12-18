package com.marquino.pos

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LedgerTest {
    private val timestamp = 1_800_000_000_000L
    private val product = LedgerEntry("version", PRODUCT, json(
        "product_id" to "p", "name" to "USB cable", "category" to "Cables", "cost" to 5_000, "price" to 8_000,
    ), timestamp)
    private val stock = LedgerEntry("opening", STOCK, json("product_id" to "p", "delta" to 1,
        "reason" to "Opening stock"), timestamp)

    @Test fun duplicateRetryDoesNotDeductStockTwice() {
        val cashSale = sale("sale-from-tablet", "Tablet")
        val result = projectLedger(listOf(product, stock, cashSale, cashSale))
        assertEquals(1, result.sales.size)
        assertEquals(0L, result.products.single().quantity)
        assertEquals(8_000L, result.drawer(shopDay(timestamp), "Tablet"))
    }

    @Test fun twoOfflineSalesForLastUnitArePreserved() {
        val result = projectLedger(listOf(product, stock, sale("tablet", "Tablet"), sale("phone", "Phone")))
        assertEquals(2, result.sales.size)
        assertEquals(-1L, result.products.single().quantity)
        assertEquals(16_000L, result.totals(shopDay(timestamp)).sales)
    }

    @Test fun costUpdatesLeaveHistoricalProfitAndReceiptIntact() {
        val adjustedCost = LedgerEntry("new-version", PRODUCT, json(
            "product_id" to "p", "name" to "USB cable", "category" to "Cables", "cost" to 6_000, "price" to 9_000,
        ), timestamp + 1)
        val result = projectLedger(listOf(product, stock, sale("sale-from-tablet", "Tablet"), adjustedCost))
        assertEquals(3_000L, result.sales.single().profit)
        assertEquals(9_000L, result.products.single().price)
        assertTrue(plainReceipt(result.sales.single(), copy = true).contains("PHP 80.00"))
    }

    @Test fun moneyUsesExactCents() {
        assertEquals(1_234L, parseMoney("12.34"))
        assertNull(parseMoney("12.341"))
        assertNull(parseMoney("-1"))
    }

    private fun sale(id: String, register: String) = LedgerEntry(id, SALE, json(
        "lines" to JSONArray(listOf(SaleLine("p", "version", "USB cable", 1, 8_000, 5_000).payload())),
        "cash" to 10_000, "register" to register,
    ), timestamp)
}
