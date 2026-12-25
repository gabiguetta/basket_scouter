package com.salesfinder.app.data

import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.int
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

/** The phone's own copy of the list: no change is lost or applied twice, whatever the connection does. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShoppingStoreTest {
    @get:Rule val dir = TemporaryFolder()

    /** Enough of a server for these tests: applies adds and ticks, once per op. ListSyncServerTest uses the real one. */
    private class Server : ListRemote {
        val lines = mutableListOf<ShoppingItem>()
        val done = mutableMapOf<String, Long>()
        var down = false
        var loseAnswer = false
        var calls = 0
        override suspend fun syncList(ops: JsonArray): ListSyncResult {
            calls++
            if (down) throw IOException("down")
            for (o in ops.map { it.jsonObject }) {
                val op = o["op"]!!.jsonPrimitive.content
                if (op in done) continue
                fun line() = o["item"]!!.jsonPrimitive.let { if (it.isString) done[it.content] else it.content.toLong() }
                when (o["do"]!!.jsonPrimitive.content) {
                    "add" -> { val id = 1000L + done.size; lines += ShoppingItem(id, o["text"]!!.jsonPrimitive.content); done[op] = id }
                    "set" -> { val id = line(); done[op] = 0; lines.replaceAll { l ->
                        if (l.id != id) l else l.copy(checked = o["checked"]?.jsonPrimitive?.content?.toBoolean() ?: l.checked,
                            qty = o["qty"]?.jsonPrimitive?.int ?: l.qty) } }
                    "delete" -> { val id = line(); done[op] = 0; lines.removeAll { it.id == id } }
                    "clear" -> { val ids = o["items"]!!.jsonArray.map { it.jsonPrimitive.content }; done[op] = 0
                        lines.removeAll { it.checked && "${it.id}" in ids } }
                }
            }
            if (loseAnswer) throw IOException("answer lost")
            return ListSyncResult(lines.toList(), "v${done.size}", done.toMap())
        }
        override suspend fun listVersion(): String { if (down) throw IOException("down"); return "v${done.size}" }
    }

    private var stuck = 0
    /** Its background sync is switched off, so each test decides when the phone reaches the server. */
    private fun phone(server: Server, file: File) =
        ShoppingStore(file, server, onStuck = { stuck++ }, scope = CoroutineScope(Job().apply { cancel() }))
    private fun ShoppingStore.shown() = items.map { Triple(it.text, it.qty, it.checked) }

    @Test fun worksWithoutAConnectionAndSurvivesARestart() = runBlocking {
        val server = Server().apply { down = true }
        val file = File(dir.root, "list.json")
        phone(server, file).apply {
            add(listOf("2 חלב", "לחם"))
            set(items.first { it.text == "לחם" }.id, checked = true)
            assertFalse(sync())
            assertTrue(offline); assertEquals(3, waiting); assertEquals(1, stuck)
        }
        val reopened = phone(server, file)
        assertEquals(listOf(Triple("חלב", 2, false), Triple("לחם", 1, true)), reopened.shown())
        server.down = false
        assertTrue(reopened.sync())
        assertEquals(0, reopened.waiting); assertFalse(reopened.offline)
        assertEquals(listOf("2 חלב" to false, "לחם" to true), server.lines.map { it.text to it.checked })
        server.down = true
        assertEquals(2, phone(server, file).items.size)      // opened later in the store: the last copy is there
    }

    @Test fun lostAnswerDoesNotAddTwice() = runBlocking {
        val server = Server().apply { loseAnswer = true }
        val p = phone(server, File(dir.root, "l"))
        p.add(listOf("חלב"))
        assertFalse(p.sync()); assertFalse(p.sync())
        server.loseAnswer = false
        p.sync()
        assertEquals(1, server.lines.size); assertEquals(1, p.items.size)
    }

    @Test fun aDialogOpenedBeforeSyncStillEditsTheRightLine() = runBlocking {
        val server = Server()
        val p = phone(server, File(dir.root, "l"))
        val id = p.add(listOf("חלב")).single().item.id
        assertTrue(id < 0); assertEquals(null, p.serverId(id))
        p.sync()
        assertEquals(1000L, p.serverId(id))
        p.set(id, qty = 4)
        assertEquals(4, p.items.single().qty)
        p.sync()
        assertEquals(4, server.lines.single().qty)
    }

    @Test fun addingAgainRaisesTheAmount() {
        val p = phone(Server(), File(dir.root, "l"))
        p.add(listOf("חלב"))
        val again = p.add(listOf("2 חלב")).single()
        assertTrue(again.merged); assertEquals(1, again.qtyBefore); assertEquals(3, again.item.qty)
        assertEquals(1, p.items.size)
        p.set(p.items.single().id, checked = true)
        assertFalse(p.add(listOf("חלב")).single().merged)      // bought already: a new line
        p.clearChecked()
        assertEquals(listOf(Triple("חלב", 1, false)), p.shown())
    }

    @Test fun keepPaste() {
        val p = phone(Server(), File(dir.root, "l"))
        p.add(listOf("☐ שיבולת שועל", "", "☑ מלח", "[ ] 3 חלב", "- קפה", "  "))
        assertEquals(listOf(Triple("שיבולת שועל", 1, false), Triple("חלב", 3, false), Triple("קפה", 1, false), Triple("מלח", 1, true)), p.shown())
    }

    @Test fun damagedFileStartsOver() {
        val f = File(dir.root, "l").apply { writeText("{\"items\": [{\"id\"") }
        assertEquals(0, phone(Server(), f).items.size)
    }

    @Test fun pollSeesTheOtherPhone() = runBlocking {
        val server = Server()
        val a = phone(server, File(dir.root, "a")); val b = phone(server, File(dir.root, "b"))
        a.sync(); b.sync()
        a.add(listOf("חלב")); a.sync()
        val before = server.calls
        b.poll(); assertEquals("חלב", b.items.single().text)
        b.poll(); assertEquals(before + 1, server.calls)       // nothing new: no second download
        server.down = true; b.poll(); assertTrue(b.offline)
        server.down = false; b.poll(); assertFalse(b.offline)
    }

    /** A number in a product's own name is its pack: "4*56" wipes are not 56 packs. */
    @Test fun undoBringsLinesBackAsTheyWere() {
        val p = phone(Server(), dir.newFile("undo.json").also { it.delete() })
        p.add(listOf("3 חלב", "☑ קמח", "ביצים"))
        val before = p.shown()
        val gone = p.items.toList()
        gone.forEach { p.delete(it.id) }
        p.restore(gone)
        assertEquals(before.toSet(), p.shown().toSet())
        // A bought line returns as bought, also when the same words are on the list again
        val flour = p.items.first { it.text == "קמח" }
        p.delete(flour.id); p.add(listOf("קמח")); p.restore(listOf(flour))
        assertEquals(setOf(false, true), p.items.filter { it.text == "קמח" }.map { it.checked }.toSet())
        // ...and an open one joins the new line, with both amounts
        val milk = p.items.first { it.text == "חלב" }
        p.delete(milk.id); p.add(listOf("חלב")); p.restore(listOf(milk))
        assertEquals(4, p.items.single { it.text == "חלב" }.qty)
    }

    @Test fun aDeletedLineWithANumberInItComesBackAsItWas() {
        val p = phone(Server(), File(dir.root, "l"))
        val (line) = p.add(listOf("מגבונים 4*56"), product = "07290000000000", productName = "מגבונים 4*56")
        p.set(line.item.id, unlink = true)
        val gone = p.items.single()
        p.delete(gone.id); p.restore(listOf(gone))
        assertEquals("מגבונים 4*56" to 1, p.items.single().let { it.text to it.qty })
    }

    @Test fun aProductsNameIsNotAnAmount() {
        val name = "מגב.האגיס ללא בישום 4*56"
        assertEquals(1 to name, ListText.parse(name, isName = true)!!.let { it.qty to it.name })
        assertEquals(56, ListText.parse(name)!!.qty)
    }

    /** The same cases as the server's test: what's shown while offline is what the server will make of it. */
    @Test fun readsAmountsLikeTheServer() {
        val cases = Api.json.parseToJsonElement(javaClass.classLoader!!.getResource("list_text.json")!!.readText()).jsonArray
        assertTrue(cases.size > 40)
        for (c in cases.map { it.jsonObject }) {
            val text = c["text"]!!.jsonPrimitive.content
            assertEquals(text, c["qty"]!!.jsonPrimitive.int to c["name"]!!.jsonPrimitive.content, ListText.quantity(text))
        }
    }
}
