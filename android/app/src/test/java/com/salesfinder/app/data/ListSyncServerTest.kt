package com.salesfinder.app.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.random.Random

/**
 * Two phones and the real server (a copy of it: only with -Pqa.list=<address>), with calls and
 * answers lost at random. What a phone shows must be what the server makes of its changes, and both
 * phones must end up with the same list.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ListSyncServerTest {
    @get:Rule val dir = TemporaryFolder()

    private class Flaky(val api: Api, val rnd: Random) : ListRemote {
        var steady = false
        override suspend fun syncList(ops: JsonArray): ListSyncResult {
            if (!steady && rnd.nextInt(4) == 0) throw IOException("no reception")
            val r = api.syncList(ops)
            if (!steady && rnd.nextInt(4) == 0) throw IOException("answer lost")
            return r
        }
        override suspend fun listVersion() = api.listVersion()
    }

    @Test fun twoPhonesConverge() = runBlocking {
        val url = System.getProperty("qa.list")!!
        val texts = listOf("חלב", "2 חלב", "חלב x3", "לחם", "קפה 200", "☑ מלח", "שני יוגורט", "12 ביצים", "במבה", "תה")
        repeat(25) { seed ->
            val rnd = Random(seed)
            val household = "qa-list-" + UUID.randomUUID()
            val remotes = List(2) { Flaky(Api(url, household), rnd) }
            val files = List(2) { File(dir.root, "$seed-$it") }
            fun open(i: Int) = ShoppingStore(files[i], remotes[i], scope = CoroutineScope(Job().apply { cancel() }))
            val phones = MutableList(2) { open(it) }
            repeat(60) {
                val i = rnd.nextInt(2); val p = phones[i]
                val line = p.items.randomOrNull(rnd)
                when (rnd.nextInt(12)) {
                    in 0..3 -> p.add(List(rnd.nextInt(1, 3)) { texts.random(rnd) })
                    4, 5 -> line?.let { p.set(it.id, checked = !it.checked) }
                    6 -> line?.let { p.set(it.id, qty = rnd.nextInt(1, 9)) }
                    7 -> line?.let { p.set(it.id, text = texts.random(rnd).removePrefix("☑ ")) }
                    8 -> line?.let { p.set(it.id, product = "07290004131074", productName = "חלב תנובה") }
                    9 -> line?.let { p.delete(it.id) }
                    10 -> p.clearChecked()
                    11 -> phones[i] = open(i)          // the app was closed and opened again
                }
                if (rnd.nextInt(3) == 0) phones[i].sync()
            }
            remotes.forEach { it.steady = true }
            // Alone with the server, a phone's own view of its waiting changes is what the server makes of them
            phones[0].sync(); phones[1].sync(); phones[0].sync(); phones[1].sync()
            val before = phones[0].let { p ->
                p.add(listOf("2 חלב", "לחם", "חלב")); p.items.firstOrNull()?.let { p.set(it.id, checked = true) }
                p.add(listOf("חלב")); p.items.map { listOf(it.text, it.qty, it.checked) }
            }
            phones[0].sync()
            assertEquals("seed $seed", before, phones[0].items.map { listOf(it.text, it.qty, it.checked) })
            phones[1].poll()
            assertEquals("seed $seed", phones[0].items, phones[1].items)
            assertEquals(0, phones[0].waiting + phones[1].waiting)
            phones[0].items.forEach { phones[0].delete(it.id) }; phones[0].sync()
        }
    }
}
