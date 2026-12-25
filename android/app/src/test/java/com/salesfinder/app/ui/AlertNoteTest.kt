package com.salesfinder.app.ui

import com.salesfinder.app.data.Alert
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A row compared with a similar product (another barcode) must say so. */
class AlertNoteTest {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private fun alert(similar: String?): Alert {
        val all = json.parseToJsonElement(javaClass.getResource("/api/alerts.json")!!.readText())
        val row = find(all)!!
        val a = json.decodeFromJsonElement(Alert.serializer(), row)
        val n = a.nearby!!
        return a.copy(nearby = n.copy(cheapestOther = n.cheapestOther.copy(similar = similar)))
    }

    /** The first alert that is a deal against another store. */
    private fun find(e: kotlinx.serialization.json.JsonElement): kotlinx.serialization.json.JsonElement? = when (e) {
        is kotlinx.serialization.json.JsonArray -> e.firstNotNullOfOrNull { find(it) }
        is kotlinx.serialization.json.JsonObject ->
            if ("reasons" in e && "\"deal\"" in e["reasons"].toString() && "cheapest_other" in e["nearby"].toString()) e
            else e.values.firstNotNullOfOrNull { find(it) }
        else -> null
    }

    @Test fun sameProduct() {
        val note = alertNote(alert(null))!!
        assertFalse(note, "מוצר דומה" in note)
    }

    @Test fun similarProductIsNamed() {
        val a = alert("סוכר אחר")
        assertTrue(cheaperThan(a)!!, "פחות ממוצר דומה ב" in cheaperThan(a)!!)
        assertTrue(alertNote(a)!!, "שם: סוכר אחר" in alertNote(a)!!)
    }

    @Test fun sameNameIsNotRepeated() {
        val a = alert(null).let { it.copy(nearby = it.nearby!!.copy(cheapestOther = it.nearby!!.cheapestOther.copy(similar = it.name))) }
        assertEquals(1, Regex("מוצר דומה").findAll(alertNote(a)!!).count())
        assertFalse("שם:" in alertNote(a)!!)
    }
}
