package com.salesfinder.app.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BarcodesTest {
    @Test fun validEan13() {
        assertTrue(Barcodes.isValidGtin("7290100687109"))   // Bamba nougat
        assertFalse(Barcodes.isValidGtin("7290100687108"))  // one digit misread
        assertFalse(Barcodes.isValidGtin("72901006871"))    // wrong length
    }

    @Test fun normalizeStripsNoise() {
        assertEquals("7290100687109", Barcodes.normalize(" 7290100687109\n"))
        assertNull(Barcodes.normalize("7290100687108"))
        assertNull(Barcodes.normalize(null))
    }

    @Test fun expandUpcE() {
        assertEquals("042100005264", Barcodes.expandUpcE("04252614"))
        assertEquals("042100005264", Barcodes.expandUpcE("0425261"))
        assertEquals("042100005264", Barcodes.expandUpcE("425261"))
        assertNull(Barcodes.expandUpcE("04252615"))          // bad check digit
        assertEquals("042100005264", Barcodes.normalize("04252614", isUpcE = true))
    }

    @Test fun stableReaderNeedsRepeats() {
        val r = StableReader(2)
        assertFalse(r.offer("A"))
        assertFalse(r.offer("B"))
        assertTrue(r.offer("B"))
    }
}
