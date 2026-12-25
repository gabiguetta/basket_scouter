package com.salesfinder.app.alerts

import com.salesfinder.app.data.Alert
import com.salesfinder.app.data.Offer
import com.salesfinder.app.data.OtherStorePrice
import com.salesfinder.app.data.ReceiptResult
import com.salesfinder.app.data.StaleStore
import com.salesfinder.app.data.StoreComparison
import com.salesfinder.app.ui.receiptBottomLine
import com.salesfinder.app.ui.staleText
import com.salesfinder.app.ui.worthTakingHere
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class NewsTest {
    private fun a(product: String, price: Double, offer: Boolean = true, saving: Double = 5.0, last: String? = null, match: String = "exact") =
        Alert("rami", "34", itemCode = product, gtin = product, product = product, name = product, regularPrice = 20.0, effectivePrice = price,
            offer = if (offer) Offer("מבצע", price) else null, saving = saving, lastBought = last, match = match)
    private fun names(l: List<Alert>) = l.map { it.name }

    @Test fun onlyNewOrCheaperOffersAreNews() {
        val (first, seen) = AlertsWorker.news(listOf(a("1", 10.0), a("2", 10.0)), null, 100)
        assertEquals(emptyList<String>(), names(first))                  // the first check only takes note
        val (again, seen2) = AlertsWorker.news(listOf(a("1", 10.0), a("2", 12.0), a("3", 9.0), a("4", 9.0, offer = false)), seen, 101)
        assertEquals(listOf("3"), names(again))                          // same price, dearer, new offer, no offer
        assertEquals(listOf("1"), names(AlertsWorker.news(listOf(a("1", 8.0), a("3", 9.0)), seen2, 102).first))
        // not there for a while (another store's file was late): the same price is no news; after two weeks it is
        val (_, gone) = AlertsWorker.news(emptyList(), seen2, 103)
        assertEquals(emptyList<String>(), names(AlertsWorker.news(listOf(a("1", 10.0)), gone, 110).first))
        assertEquals(listOf("1"), names(AlertsWorker.news(listOf(a("1", 10.0)), gone, 130).first))
    }

    @Test fun inTheStoreOnlyWhatIsWorthTaking() {
        val today = LocalDate.of(2026, 12, 25)
        val all = listOf(a("1", 5.0), a("2", 5.0, offer = false), a("3", 5.0, saving = 1.5), a("4", 5.0, last = "2026-12-24"),
            a("5", 5.0, last = "2026-11-24", saving = 9.0), a("6", 5.0, match = "family"), a("07", 5.0))
        assertEquals(listOf("5", "1"), names(worthTakingHere(all, setOf("7"), today)))
    }

    @Test fun storesLeftOutAreNamed() {
        assertNull(staleText(emptyList()))
        assertEquals("רמי לוי לא בהשוואה: המחירים שלה לא התעדכנו מאז 25/12.",
            staleText(listOf(StaleStore("rami-levy", "34", "רמי לוי (רחוב 1)", "2026-12-25 00:10:00"))))
    }

    @Test fun theReceiptInOneLine() {
        val today = LocalDate.of(2026, 12, 25)
        fun c(name: String, matched: Int, saving: Double) = StoreComparison(name, "1", name, matched, 12, 100.0, 100.0 - saving, saving, saving)
        fun line(day: String, vararg c: StoreComparison) = receiptBottomLine(ReceiptResult(purchasedAt = day, comparisons = c.toList()), today)
        assertEquals("10 מתוך 12 המוצרים נמכרים גם ברמי לוי, ושם הם עולים היום ₪15.44 פחות.",
            line("2026-12-20 10:00:00", c("BE", 1, 40.0), c("רמי לוי", 10, 15.44), c("חביב", 9, -3.0)))
        assertEquals("על המוצרים שנמכרים גם בחנויות האחרות שלכם, לא הייתם משלמים פחות באף אחת מהן.", line("2026-12-20", c("חביב", 9, -3.0)))
        assertNull(line("2026-12-20", c("חביב", 9, 2.0)))          // too little to say
        assertNull(line("2026-11-11", c("רמי לוי", 10, 15.0)))     // today's prices say nothing about then
        assertNull(line("2026-12-20", c("BE", 1, 40.0)))           // one product of twelve
    }

    @Test fun aStoreMissingForDaysPausesAlertsButNotForever() {
        val today = java.time.LocalDate.parse("2026-12-20").toEpochDay()
        assertTrue(AlertsWorker.justMissing("2026-12-16 08:00:00", today))
        assertFalse(AlertsWorker.justMissing("2026-12-01 08:00:00", today))
        assertFalse(AlertsWorker.justMissing(null, today))
    }
}
