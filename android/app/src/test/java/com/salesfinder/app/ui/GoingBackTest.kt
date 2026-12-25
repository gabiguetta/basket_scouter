package com.salesfinder.app.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.waitUntilDoesNotExist
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import androidx.compose.material3.Text
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.test.core.app.ApplicationProvider
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.Settings
import com.salesfinder.app.data.ShoppingStore
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Open a product from a list, go back: the same tab, at the same place, with everything loaded so far. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "iw-w411dp-h914dp", application = android.app.Application::class)
@OptIn(ExperimentalTestApi::class)
class GoingBackTest {
    @get:Rule val ui = createComposeRule()
    private val server = MockWebServer()
    private lateinit var nav: NavHostController

    private fun price(kind: String, i: Int) = """{"chain":"r","store_id":"1","item_code":"$kind$i","gtin":"${1000 + i}",
        "name":"$kind-$i.","regular_price":10,"effective_price":8}"""
    private fun product(i: Int) = """{"product":"p$i","name":"מוצר-$i."}"""
    private fun stock(i: Int) = """{"chain":"r","store_id":"1","item_code":"s$i","gtin":"${1000 + i}","name":"מלאי-$i.",
        "price":8,"regular":12,"off_pct":33,"category":"pantry"}"""

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                asked += "${System.currentTimeMillis() % 100000} ${request.path}"
                val url = request.requestUrl!!
                val from = url.queryParameter("offset")?.toInt() ?: 0
                val n = url.queryParameter("limit")?.toInt() ?: 0
                fun page(row: (Int) -> String) = (from until minOf(100, from + n)).joinToString(",") { row(it) }
                val path = url.encodedPath
                val body = when {
                    // Searching "9": the server finds 9, 19, 29... in the whole list
                    path.endsWith("/cheaper") && url.queryParameter("q") != null ->
                        "[" + (0 until 100).filter { url.queryParameter("q")!! in "$it" }.drop(from).take(n).joinToString(",") { price("זול", it) } + "]"
                    path.endsWith("/cheaper") -> "[${page { price("זול", it) }}]"
                    path == "/stock-up" -> """{"total":100,"items":[${page(::stock)}]}"""
                    path == "/alerts" -> """{"personal":true,"stores":[{"chain":"r","store_id":"1","alerts":[${price("שלי", 1).dropLast(1)},"nearby":{"is_deal":true,"cheapest_other":{"chain":"b","store_id":"2","store":"ברקת","price":10},"pct_below":20}}]}]}"""
                    path == "/my-products" -> "[${(0 until 60).joinToString(",", transform = ::product)}]"
                    else -> "[]"
                }
                // The test rule resumes work on the network's thread, and an answer that lands while the screen
                // is still being drawn gets lost: answer a little later. (The app resumes on the main thread.)
                return MockResponse().setBody(body).setHeader("Content-Type", "application/json")
                    .setBodyDelay(if (path == "/my-products" || path == "/receipts") 700 else 100, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
        }
        server.start()
    }
    @After fun stop() = server.shutdown()

    private fun sees(t: String) = try {
        ui.waitUntilAtLeastOneExists(hasText(t, substring = true), 15_000)
    } catch (e: Throwable) {
        val seen = ui.onAllNodes(hasText("", substring = true)).fetchSemanticsNodes().map { it.config.toString().take(90) }
        throw AssertionError("no '$t'; at=${nav.currentDestination?.route} asked=${asked.toList()} seen=$seen", e)
    }
    private val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
    private fun scrollTo(t: String) { ui.onNode(hasScrollToIndexAction() and androidx.compose.ui.test.hasAnyDescendant(hasText(".", substring = true))).performScrollToNode(hasText(t)) }

    private fun show(screen: @androidx.compose.runtime.Composable (Api, ShoppingStore, (String) -> Unit) -> Unit) {
        val api = Api(server.url("/").toString(), "test")
        val store = ShoppingStore(java.io.File.createTempFile("list", ".json").apply { delete(); deleteOnExit() }, api)
        ui.setContent {
            nav = rememberNavController()
            NavHost(nav, "screen") {
                composable("screen") { screen(api, store) { nav.navigate("product") } }
                composable("product") { Text("דף מוצר") }
            }
        }
    }
    private fun openAndBack(name: String) {
        ui.onNodeWithText(name).performClick()
        sees("דף מוצר")
        ui.waitForIdle()
        ui.runOnUiThread { nav.popBackStack() }
        ui.waitForIdle()
        Thread.sleep(600)      // everything the screen reloads has arrived
        ui.waitForIdle()
    }
    private fun storePage() = show { api, _, onProduct ->
        StoreScreen(api, emptySet(), Settings(ApplicationProvider.getApplicationContext()), "r", "1", "רמי לוי", null, onProduct, {}) {}
    }

    @Test fun storePageReturnsToTheTabAndPlace() {
        storePage()
        sees("שלכם (1)")
        ui.onNodeWithText("זול כאן").performClick()
        sees("זול-0.")
        scrollTo("הצג עוד")
        ui.onNodeWithText("הצג עוד").performClick()
        ui.waitUntil(15_000) { runCatching { scrollTo("זול-45.") }.isSuccess }
        openAndBack("זול-45.")
        ui.onNodeWithText("זול כאן").assertIsSelected()
        ui.onNodeWithText("זול-45.").assertIsDisplayed()
        // The other tab still opens, and this one keeps its place.
        ui.onNodeWithText("שלכם (1)").performClick()
        sees("שלי-1.")
        ui.onNodeWithText("זול כאן").performClick()
        ui.onNodeWithText("זול-45.").assertIsDisplayed()
    }

    @Test fun searchCoversTheWholeListAndStaysAfterGoingBack() {
        storePage()
        sees("שלכם (1)")
        ui.onNodeWithText("זול כאן").performClick()
        sees("זול-0.")
        ui.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextInput("9")
        ui.waitUntilDoesNotExist(hasText("זול-0."), 15_000)
        sees("זול-9.")
        scrollTo("זול-99.")                    // far beyond the first page, without "more"
        ui.onNodeWithText("הצג עוד").assertDoesNotExist()
        openAndBack("זול-99.")
        ui.onNodeWithText("זול-99.").assertIsDisplayed()
        ui.onNode(androidx.compose.ui.test.hasSetTextAction()).performTextClearance()
        sees("זול-0.")
    }

    @Test fun storePageStartsOnYourProductsAndStaysThere() {
        storePage()
        sees("שלכם (1)")
        ui.onNodeWithText("שלכם (1)").assertIsSelected()
        sees("₪2.00 פחות מברקת (20%)")
        openAndBack("שלי-1.")
        ui.onNodeWithText("שלכם (1)").assertIsSelected()
    }

    @Test fun stockUpReturnsToThePlace() {
        show { api, store, onProduct -> StockUpScreen(api, store, emptySet(), onProduct, {}) {} }
        sees("מלאי-0.")
        scrollTo("הצג עוד")
        ui.onNodeWithText("הצג עוד").performClick()
        ui.waitUntil(15_000) { runCatching { scrollTo("מלאי-45.") }.isSuccess }
        openAndBack("מלאי-45.")
        ui.onNodeWithText("מלאי-45.").assertIsDisplayed()
    }

    @Test fun myProductsReturnsToThePlace() {
        show { api, store, onProduct -> MyProductsScreen(api, store, emptySet(), onProduct, {}, {}) }
        sees("מוצר-0.")
        scrollTo("מוצר-45.")
        ui.runOnUiThread { nav.navigate("product") }
        sees("דף מוצר")
        ui.runOnUiThread { nav.popBackStack() }
        ui.waitForIdle(); Thread.sleep(600); ui.waitForIdle()
        ui.onNodeWithText("מוצר-45.").assertIsDisplayed()
    }
}
