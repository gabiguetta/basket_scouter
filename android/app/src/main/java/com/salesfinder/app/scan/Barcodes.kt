package com.salesfinder.app.scan

/**
 * Barcode helpers used before anything is sent to the server.
 *
 * The camera sometimes misreads a digit; a GS1 check digit catches nearly all
 * of those, so invalid reads are dropped on the phone instead of producing a
 * "not found" screen.
 */
object Barcodes {
    private val GTIN_LENGTHS = setOf(8, 12, 13, 14)

    fun checkDigit(payload: String): Int {
        var total = 0
        payload.reversed().forEachIndexed { i, ch -> total += (ch - '0') * if (i % 2 == 0) 3 else 1 }
        return (10 - total % 10) % 10
    }

    fun isValidGtin(code: String): Boolean =
        code.length in GTIN_LENGTHS && code.all { it in '0'..'9' } &&
            checkDigit(code.dropLast(1)) == code.last() - '0'

    /**
     * Expand a UPC-E code (6, 7 or 8 digits) to its 12-digit UPC-A form.
     * Prices are published under UPC-A/EAN-13, never UPC-E.
     */
    fun expandUpcE(raw: String): String? {
        if (!raw.all { it in '0'..'9' }) return null
        val (ns, body) = when (raw.length) {
            6 -> '0' to raw
            7, 8 -> raw[0] to raw.substring(1, 7)
            else -> return null
        }
        if (ns != '0' && ns != '1') return null
        val d = body
        val mfrProduct = when (d[5]) {
            '0', '1', '2' -> "${d[0]}${d[1]}${d[5]}0000${d[2]}${d[3]}${d[4]}"
            '3' -> "${d[0]}${d[1]}${d[2]}00000${d[3]}${d[4]}"
            '4' -> "${d[0]}${d[1]}${d[2]}${d[3]}00000${d[4]}"
            else -> "${d[0]}${d[1]}${d[2]}${d[3]}${d[4]}0000${d[5]}"
        }
        val payload = "$ns$mfrProduct"
        val upcA = payload + checkDigit(payload)
        if (raw.length == 8 && raw[7] != upcA.last()) return null // the UPC-E check digit is the UPC-A one
        return upcA
    }

    /** A scanner value ready for the API, or null if it can't be a product barcode. */
    fun normalize(raw: String?, isUpcE: Boolean = false): String? {
        val digits = raw?.filter { it in '0'..'9' } ?: return null
        val code = if (isUpcE) expandUpcE(digits) ?: return null else digits
        return code.takeIf { isValidGtin(it) }
    }
}

/**
 * Accepts a value only after it was read [requiredReads] times in a row,
 * which filters out single-frame misreads that happen to pass the check digit.
 */
class StableReader(private val requiredReads: Int = 2) {
    private var last: String? = null
    private var count = 0

    @Synchronized
    fun offer(value: String): Boolean {
        if (value == last) count++ else {
            last = value
            count = 1
        }
        return count >= requiredReads
    }
}
