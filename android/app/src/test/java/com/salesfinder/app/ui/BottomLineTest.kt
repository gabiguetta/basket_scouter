package com.salesfinder.app.ui

import com.salesfinder.app.data.PlanStore
import com.salesfinder.app.data.ShoppingPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What the plan's summary says about the whole list. */
class BottomLineTest {
    private fun s(name: String, goods: Double, missing: List<String> = emptyList(), missingCost: Double = 0.0, delivery: Double = 0.0,
                  extra: Double = 0.0, enough: Boolean = true) =
        PlanStore(name, "1", "$name (רחוב 1)", 5 - missing.size, 5, goods + extra, missing, missingCost, goods + missingCost,
            extra = extra, delivery = delivery, sum = goods + missingCost + delivery, enough = enough)
    private fun line(vararg stores: PlanStore) = bottomLine(ShoppingPlan(stores = stores.toList(), best = stores.first()))

    @Test fun aClearWinner() {
        val b = line(s("רמי לוי", 46.4, listOf("צ'יפס"), 17.9), s("ברקת", 69.6), s("מחסני השוק", 10.0, enough = false))
        assertEquals("הכי זול סך הכול: רמי לוי", b.title)
        assertEquals(64.3, b.sum!!, 0.001)
        assertEquals("₪5.30 פחות מברקת, הבאה בתור", b.versus)
        assertEquals("₪46.40 על 4 מתוך 5 הפריטים + כ-₪17.90 על מה שחסר שם (צ'יפס), בחנות אחרת", b.made)
        assertNull(b.extra)
    }

    @Test fun almostTheSame() {
        val b = line(s("ברקת", 60.0), s("חביב", 60.5))
        assertEquals("כמעט אותו מחיר בחביב", b.versus)
        assertEquals("כל הפריטים נמצאים שם", b.made)
    }

    @Test fun aStoreWithMoreOfTheListIsntCalledCheapest() =
        assertEquals("הכי כדאי, כי יש שם יותר מהרשימה: חביב", line(s("חביב", 60.0), s("רמי לוי", 50.0, listOf("סוכר"), 7.0)).title)

    @Test fun aCheaperStoreThatLacksItems() =
        assertEquals("ברמי לוי יוצא ₪3.00 פחות, אבל חסר שם: סוכר",
            line(s("חביב", 60.0), s("רמי לוי", 50.0, listOf("סוכר"), 7.0)).versus)

    @Test fun deliveryAndBuyingMore() {
        val b = line(s("ויקטורי", 200.0, delivery = 35.9, extra = 12.0), s("ברקת", 260.0))
        assertEquals(235.9, b.sum!!, 0.001)
        assertEquals("₪200.00 על 5 מתוך 5 הפריטים + כ-₪35.90 משלוח", b.made)
        assertEquals("בקופה תשלמו עוד ₪12.00, כי חלק מהמבצעים דורשים לקנות יותר מהמתוכנן", b.extra)
    }

    @Test fun noStoreHasHalf() {
        val b = line(s("ברקת", 10.0, enough = false))
        assertEquals("אין חנות אחת עם לפחות חצי מהרשימה", b.title)
        assertNull(b.sum)
    }

    @Test fun oneStoreOnly() = assertEquals("רק שם יש לפחות חצי מהרשימה: ברקת", line(s("ברקת", 10.0)).title)

    @Test fun aTieNamesBoth() {
        val b = line(s("ברקת", 60.0), s("חביב", 60.0))
        assertEquals("הכי זול סך הכול: ברקת, ובאותו מחיר חביב", b.title)
        assertNull(b.versus)
    }

    @Test fun howMuchThePriceIsFor() {
        fun p(qty: Int, kg: Double?, weighted: Boolean = true) = com.salesfinder.app.data.PlanPrice(price = 3.96, qty = qty, isWeighted = weighted, kg = kg, unitPrice = 9.9)
        assertEquals("×4 · כ-0.4 ק\"ג (הערכה) · ₪9.90 לק\"ג", amountText(p(4, 0.4)))
        assertEquals("מחיר לק\"ג", amountText(p(1, null)))
        assertEquals("×2", amountText(p(2, null, weighted = false)))
        assertNull(amountText(p(1, null, weighted = false)))
    }
}
