package com.salesfinder.app.data

import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decodes responses captured from the backend (src/test/resources/api; the shopping in them is made up),
 * so a server/app mismatch fails here instead of on the phone.
 * Refresh them by re-running the capture snippet when the API changes.
 */
class ApiContractTest {
    private fun <T> load(name: String, d: DeserializationStrategy<T>): T {
        val text = javaClass.classLoader!!.getResource("api/$name.json")!!.readText()
        return Api.json.decodeFromString(d, text)
    }

    @Test fun scanFound() {
        val r = load("scan_found", ScanResult.serializer())
        assertTrue(r.found)
        assertEquals("gtin", r.barcode.kind)
        assertTrue(r.stores.size >= 2)
        val cheapest = r.cheapest!!
        assertTrue(r.stores.all { it.effectivePrice >= cheapest.effectivePrice || it.possibleCodeCollision })
        assertTrue(r.stores.any { it.offer != null })
        assertTrue(r.stores.any { it.vsAverage != null })
    }

    @Test fun scanCollisionIsFlagged() {
        val r = load("scan_collision", ScanResult.serializer())
        assertTrue(r.stores.all { it.possibleCodeCollision })
        assertNull(r.cheapest)
    }

    @Test fun scanInvalidAndMissing() {
        val bad = load("scan_invalid", ScanResult.serializer())
        assertFalse(bad.found)
        assertEquals("invalid", bad.barcode.kind)
        val missing = load("scan_missing", ScanResult.serializer())
        assertFalse(missing.found)
        assertTrue(missing.notCarriedAt.isNotEmpty())
    }

    @Test fun storesAndOverview() {
        val stores = load("stores", ListSerializer(StoreInfo.serializer()))
        assertTrue(stores.any { it.key == "rami-levy:34" })
        val o = load("overview", Overview.serializer())
        assertEquals(2, o.stores.size)
        assertTrue(o.priceIndex.stores.isNotEmpty())
        assertTrue(o.stores.all { it.deals.size <= 5 && it.bestValue.size <= 5 })
    }

    @Test fun receiptComparison() {
        val r = load("receipt", ReceiptResult.serializer())
        assertNull(r.error)
        assertEquals("super-bareket", r.store!!.chain)
        assertTrue(r.total!! > 0)
        val rami = r.comparisons.first { it.chain == "rami-levy" }
        assertTrue(rami.saving > 0 && rami.itemsMatched <= rami.itemsTotal)
        val gap = rami.biggestGap!!
        assertEquals(gap.gap, rami.items.maxOf { it.gap }, 0.001)
        assertTrue(r.comparisons.zipWithNext().all { (a, b) -> a.saving >= b.saving })
        val c = r.completeness!!
        assertTrue(c.complete)
        assertEquals(r.total!!, c.linesSum, 0.001)
    }

    @Test fun personalAlerts() {
        val r = load("alerts", AlertsResult.serializer())
        assertTrue(r.personal && r.products > 0)
        val all = r.stores.flatMap { it.alerts }
        assertTrue(all.isNotEmpty())
        all.forEach { a ->
            assertTrue(a.reasons.isNotEmpty() && a.reasons.all { it == "deal" || it == "stock_up" })
            assertTrue(a.saving >= 0 && a.effectivePrice <= a.regularPrice + 1e-9)
            if ("deal" in a.reasons && a.history?.isDeal != true) assertTrue(a.nearby!!.cheapestOther.price > a.effectivePrice)
            a.asStorePrice()   // renders with the shared price card
        }
        assertTrue(all.any { it.match == "approximate" && it.yourName != null })
    }

    @Test fun receiptLinesForEditing() {
        val r = load("receipt", ReceiptResult.serializer())
        assertEquals(1L, r.receiptId)
        assertEquals(13, r.lines.size)
        val bag = r.lines.single { it.excluded }
        assertEquals("33", bag.code)
        assertTrue(r.lines.filter { it.weightKg != null }.all { it.unitPrice != null })
    }

    @Test fun myProducts() {
        val ps = load("my_products", ListSerializer(MyProduct.serializer()))
        assertTrue(ps.isNotEmpty() && ps.all { it.fromReceipts || it.watched })
        assertTrue(ps.filter { it.perKg }.all { it.barcode == null && ':' in it.product })
        assertTrue(ps.none { it.product.endsWith(":33") })   // the removed bag line
    }
}
