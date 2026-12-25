package com.salesfinder.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import androidx.compose.ui.test.waitUntilDoesNotExist
import androidx.test.core.app.ApplicationProvider
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.Settings
import com.salesfinder.app.data.ShoppingStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList

/** Hiding products: one by one with undo, by a word after seeing what goes, and bringing them back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "iw-w411dp-h914dp", application = android.app.Application::class)
@OptIn(ExperimentalTestApi::class)
class HidingTest {
    @get:Rule val ui = createComposeRule()
    private val server = MockWebServer()
    /** The server's rules, "kind:value". */
    private val rules = CopyOnWriteArrayList<String>()
    private var failing = false
    private val asked = CopyOnWriteArrayList<String>()

    /** 80 products; every fourth is a whisky. */
    private val names = (0 until 80).map { if (it % 4 == 0) "וויסקי מותג$it." else "אורז מותג$it." }
    private fun visible() = names.indices.filter { i ->
        "product:${1000 + i}" !in rules && !("words:וויסקי" in rules && names[i].startsWith("וויסקי"))
    }

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val path = url.encodedPath
                asked += "${request.method} ${request.path}"
                val from = url.queryParameter("offset")?.toInt() ?: 0
                val n = url.queryParameter("limit")?.toInt() ?: 0
                // The test rule resumes work on the network's thread, and an answer that lands while the screen
                // is still being drawn gets lost: answer a little later. (The app resumes on the main thread.)
                fun json(s: String) = MockResponse().setBody(s).setHeader("Content-Type", "application/json")
                    .setBodyDelay(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                if (path.startsWith("/hidden") && failing) return MockResponse().setResponseCode(500)
                return json(when {
                    path == "/hidden/preview" -> {
                        val w = url.queryParameter("words")!!
                        if (w == "וויסקי") """{"words":["וויסקי"],"total":20,"names":[${names.filter { it.startsWith("וויסקי") }.joinToString(",") { "\"$it\"" }}],"kept":["וויסקי שקונים"]}"""
                        else """{"words":["וויסקי","מותג"],"total":0}"""
                    }
                    path == "/hidden" && request.method == "POST" -> {
                        val b = Json.parseToJsonElement(request.body.readUtf8()).jsonObject
                        rules += "${b["kind"]!!.jsonPrimitive.content}:${b["value"]!!.jsonPrimitive.content}"
                        """{"kind":"x","value":"y"}"""
                    }
                    path == "/hidden" && request.method == "DELETE" -> {
                        val kind = url.queryParameter("kind")
                        if (kind == null) rules.clear() else rules -= "$kind:${url.queryParameter("value")}"
                        """{"restored":1}"""
                    }
                    path == "/hidden" -> "[" + rules.joinToString(",") {
                        val (k, v) = it.split(":"); """{"kind":"$k","value":"$v","name":"${if (k == "words") v else names[v.toInt() - 1000]}"}"""
                    } + "]"
                    path.endsWith("/cheaper") -> "[" + visible().drop(from).take(n).joinToString(",") { i ->
                        """{"chain":"r","store_id":"1","item_code":"c$i","gtin":"${1000 + i}","name":"${names[i]}","regular_price":10,"effective_price":8}"""
                    } + "]"
                    path == "/stock-up" -> """{"total":${visible().size},"items":[""" + visible().drop(from).take(n).joinToString(",") { i ->
                        """{"product":"${1000 + i}","chain":"r","store_id":"1","item_code":"c$i","gtin":"${1000 + i}","name":"${names[i]}","price":8,"regular":12,"off_pct":33,"category":"pantry"}"""
                    } + "]}"
                    path == "/overview" -> """{"price_index":{},"stores":[]}"""
                    path == "/home" -> """{"personal":true,"stores":[],"stock_up_total":${visible().size},"stock_up":[""" + visible().take(5).joinToString(",") { i ->
                        """{"product":"${1000 + i}","chain":"r","store_id":"1","item_code":"c$i","gtin":"${1000 + i}","name":"${names[i]}","price":8,"regular":12,"off_pct":33,"category":"pantry"}"""
                    } + "]}"
                    path == "/alerts" -> """{"personal":false,"stores":[]}"""
                    else -> "[]"
                })
            }
        }
        server.start()
    }
    @After fun stop() = server.shutdown()

    private fun sees(t: String) = try {
        ui.waitUntilAtLeastOneExists(hasText(t, substring = true), 15_000)
    } catch (e: Throwable) {
        val seen = ui.onAllNodes(hasText("", substring = true)).fetchSemanticsNodes().map { it.config.toString().take(90) }
        throw AssertionError("no '$t'; requests=${asked.toList()} seen=$seen", e)
    }
    private fun gone(t: String) = ui.waitUntilDoesNotExist(hasText(t, substring = true), 15_000)
    private fun scrollTo(t: String) =
        ui.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasText("מותג", substring = true))).performScrollToNode(hasText(t))
    private fun hideFirst() = ui.onAllNodesWithContentDescription("לא מעניין, להסתיר").onFirst().performClick()
    private fun show(screen: @Composable (Api, ShoppingStore) -> Unit) {
        val api = Api(server.url("/").toString(), "test")
        val store = ShoppingStore(java.io.File.createTempFile("list", ".json").apply { delete(); deleteOnExit() }, api)
        ui.setContent { screen(api, store) }
    }
    private fun storePage() = show { api, _ ->
        StoreScreen(api, emptySet(), Settings(ApplicationProvider.getApplicationContext()), "r", "1", "רמי לוי", null, {}, {}) {}
    }

    @Test fun oneProductAndUndo() {
        storePage()
        sees("וויסקי מותג0.")
        hideFirst()
        sees("הוסתר: וויסקי מותג0.")
        ui.waitUntil(15_000) { rules.toList() == listOf("product:1000") }
        ui.onNodeWithText("ביטול").performClick()
        gone("הוסתר")
        assertEquals(emptyList<String>(), rules.toList())
        sees("וויסקי מותג0.")
    }

    @Test fun aFailureBringsTheRowBackAndSaysSo() {
        failing = true
        storePage()
        sees("וויסקי מותג0.")
        hideFirst()
        sees("שגיאת שרת 500")
        gone("הוסתר")
        sees("וויסקי מותג0.")
    }

    @Test fun byWordShowsWhatGoesFirst() {
        storePage()
        sees("וויסקי מותג0.")
        hideFirst()
        sees("להסתיר גם דומים…")
        ui.onNodeWithText("להסתיר גם דומים…").performClick()
        sees("הסתרה לפי מילה")
        ui.waitUntilAtLeastOneExists(hasText("וויסקי"), 15_000)      // the word's chip
        ui.onNodeWithText("הסתרה").assertIsNotEnabled()          // nothing chosen yet
        ui.onNodeWithText("וויסקי").performClick()
        sees("יוסתרו 20 מוצרים:")
        sees("יישארו, כי אתם קונים אותם: וויסקי שקונים")
        ui.onNodeWithText("הסתרה").performClick()
        gone("הסתרה לפי מילה")
        gone("וויסקי מותג4.")
        assertEquals(listOf("product:1000", "words:וויסקי"), rules.toList())
        // Loading more neither skips nor repeats anything: all the rice is there.
        sees("אורז מותג1.")
        repeat(2) {
            scrollTo("הצג עוד")
            ui.onNodeWithText("הצג עוד").performClick()
            ui.waitForIdle(); Thread.sleep(400); ui.waitForIdle()
        }
        for (i in names.indices.filter { it % 4 != 0 }) { scrollTo(names[i]); ui.onNodeWithText(names[i]).assertExists() }
    }

    @Test fun stockUpLoadsTheRestAfterHiding() {
        show { api, store -> StockUpScreen(api, store, emptySet(), {}, {}) {} }
        sees("וויסקי מותג0.")
        repeat(3) { hideFirst(); ui.waitForIdle(); Thread.sleep(200) }
        ui.waitUntil(15_000) { rules.size == 3 }
        repeat(2) {
            scrollTo("הצג עוד")
            ui.onNodeWithText("הצג עוד").performClick()
            ui.waitForIdle(); Thread.sleep(400); ui.waitForIdle()
        }
        for (i in 3 until 80) { scrollTo(names[i]); ui.onNodeWithText(names[i]).assertExists() }
    }

    @Test fun fromTheHomeCard() {
        show { api, store ->
            HomeScreen(api, store, emptySet(), Settings(ApplicationProvider.getApplicationContext()), {}, {}, {}, {}, {})
        }
        sees("וויסקי מותג0.")
        hideFirst()
        sees("הוסתר: וויסקי מותג0.")
        ui.waitUntil(15_000) { rules.toList() == listOf("product:1000") }
        ui.onNodeWithText("ביטול").performClick()
        gone("הוסתר")
        hideFirst()
        sees("להסתיר גם דומים…")
        ui.onNodeWithText("להסתיר גם דומים…").performClick()
        ui.waitUntilAtLeastOneExists(hasText("וויסקי"), 15_000)
        ui.onNodeWithText("וויסקי").performClick()
        sees("יוסתרו 20 מוצרים:")
        ui.onNodeWithText("הסתרה").performClick()
        // The card fills up again with the next ones
        sees("אורז מותג6.")
        gone("וויסקי מותג4.")
    }

    @Test fun bringBackSomeOrAll() {
        rules += listOf("product:1001", "product:1002", "words:וויסקי")
        show { api, _ -> HiddenScreen(api, emptySet()) {} }
        sees("כל מוצר עם: וויסקי"); sees("מוצרים (2)")
        ui.onAllNodesWithText("להחזיר").onFirst().performClick()
        gone("כל מוצר עם")
        assertEquals(listOf("product:1001", "product:1002"), rules.toList())
        ui.onNodeWithText("להחזיר הכל").performClick()
        sees("להחזיר את כל המוצרים")
        ui.onAllNodesWithText("להחזיר הכל")[1].performClick()      // the dialog's
        sees("עוד לא הסתרתם כלום")
        assertEquals(emptyList<String>(), rules.toList())
    }

    @Test fun hideByTypingAWord() {
        show { api, _ -> HiddenScreen(api, emptySet()) {} }
        sees("עוד לא הסתרתם כלום")
        ui.onNode(hasSetTextAction()).performTextInput("וויסקי")
        ui.onNodeWithText("בדיקה").performClick()
        sees("יוסתרו 20 מוצרים:")
        ui.onNodeWithText("הסתרה").performClick()
        sees("כל מוצר עם: וויסקי")
    }
}
