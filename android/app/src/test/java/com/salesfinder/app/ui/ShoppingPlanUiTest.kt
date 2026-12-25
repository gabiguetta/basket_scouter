package com.salesfinder.app.ui

import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import com.salesfinder.app.data.Api
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/** The list and its prices, against canned server answers. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "iw-w411dp-h914dp", application = android.app.Application::class)
@OptIn(ExperimentalTestApi::class)
class ShoppingPlanUiTest {
    @get:Rule val ui = createComposeRule()
    private val server = MockWebServer()
    private val plans = AtomicInteger()
    @Volatile private var qty = 2
    @Volatile private var down = false
    private val trip = """{"priced_items":1,"usual":{"chain":"b","store_id":"1","store":"ברקת","total":40,"items_found":1,"of_items":1,"estimated":40},
        "cheapest":{"chain":"r","store_id":"1","store":"רמי לוי","total":30,"extra":10,"items_found":1,"of_items":1,"estimated":20,
        "buy_more":[{"id":1,"text":"שמפו","qty":2,"buy":3,"pay":30}]},"drop_in":[]}"""
    private val best = """{"chain":"r","store_id":"1","store":"רמי לוי (הסיבים)","items_found":1,"of_items":1,"total":30,"extra":10,"estimated":20,"final":20,"delivery":0,"enough":true}"""
    private val price = """"store":"רמי לוי","chain":"r","store_id":"1","name":"שמפו קרמי","price":20.0,"unit_price":10.0,"qty":2,"buy":3,"pay":30.0,
        "match":"similar","offer":"3 ב-30","tip":null"""

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                val body = when {
                    path == "/list/plan" -> { plans.incrementAndGet()
                        """{"items":[{"id":1,"text":"שמפו","cheapest":{$price},"tied":[],"as_planned":{"store":"ברקת","price":28.0},"prices":[{$price}]}],"stores":[$best],"best":$best,"trip":$trip,"unmatched":[]}""" }
                    path == "/list/sync" -> """{"version":"v$qty","items":[{"id":1,"text":"שמפו","checked":false,"qty":$qty}]}"""
                    path == "/list/version" -> """{"version":"v$qty"}"""
                    else -> "[]"
                }
                if (down) return MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_AT_START)
                return MockResponse().setBody(body).setHeader("Content-Type", "application/json")
            }
        }
        server.start()
    }
    @After fun stop() = server.shutdown()
    private fun api() = Api(server.url("/").toString(), "test")
    private val file = java.io.File.createTempFile("list", ".json").apply { delete(); deleteOnExit() }
    private fun store() = com.salesfinder.app.data.ShoppingStore(file, api())
    private fun sees(t: String) = ui.waitUntilAtLeastOneExists(hasText(t, substring = true), 15_000)

    @Test fun cheaperOnlyWhenBuyingMoreSaysSo() {
        ui.setContent { ShoppingPlanScreen(api(), store(), emptySet(), {}, {}) }
        sees("רק שם יש לפחות חצי מהרשימה: רמי לוי")
        sees("בקופה תשלמו עוד ₪10.00")
        sees("הכי זול ברמי לוי")
        sees("צריך לקנות 3 (תכננתם 2), ₪30.00 ביחד. בכמות שתכננתם: ₪28.00 בברקת")
    }

    @Test fun theCardSaysItAndIsPricedAgainWhenAnAmountChanges() {
        val store = store()
        ui.setContent { ShoppingListScreen(api(), store, emptySet()) {} }
        sees("₪20.00 פחות")
        sees("שמפו: 3 במקום 2), עוד ₪10.00 בקופה")
        val before = plans.get()
        sees("שמפו  ×2")
        qty = 5                 // changed on the other phone
        ui.waitUntil(30_000) { plans.get() > before }
        sees("שמפו  ×5")
        assertTrue(plans.get() > before)
    }

    @Test fun inAStoreWithNoReception() {
        kotlinx.coroutines.runBlocking { store().sync() }      // at home, earlier
        down = true
        val store = store()
        ui.setContent { ShoppingListScreen(api(), store, emptySet()) {} }
        sees("שמפו  ×2")
        sees("אין חיבור. הרשימה כפי שהייתה ב-")
        ui.onNode(androidx.compose.ui.test.isToggleable()).performClick()
        sees("נקנו (1)")
        sees("שינוי אחד שלכם יישלח")
        down = false
        ui.waitUntil(30_000) { !store.offline && store.waiting == 0 }
        ui.waitForIdle()
        ui.onNodeWithText("אין חיבור", substring = true).assertDoesNotExist()
    }
}
