package com.salesfinder.app

import com.salesfinder.app.ui.endsLabel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate

class DatesTest {
    private val today = LocalDate.of(2026, 12, 23)

    @Test
    fun offerEndsInPlainHebrew() {
        assertEquals("נגמר היום", endsLabel("2026-12-23 23:59", today))
        assertEquals("נגמר מחר", endsLabel("2026-12-24", today))
        assertEquals("עד\u00A03/1", endsLabel("2027-01-03 23:59:00", today))
        assertNull(endsLabel("2026-12-20", today))
        assertNull(endsLabel(null, today))
    }
}
