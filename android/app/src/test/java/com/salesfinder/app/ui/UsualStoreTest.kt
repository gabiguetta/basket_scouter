package com.salesfinder.app.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.waitUntilAtLeastOneExists
import com.salesfinder.app.data.Api
import com.salesfinder.app.data.StoreInfo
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
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "iw-w411dp-h914dp", application = android.app.Application::class)
@OptIn(ExperimentalTestApi::class)
class UsualStoreTest {
    @get:Rule val ui = createComposeRule()
    private val server = MockWebServer()
    private var state = """{"store":"r:1","chosen":false}"""
    private var sent: String? = null

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "PUT") {
                    sent = request.body.readUtf8()
                    state = """{"store":"b:9","chosen":true}"""
                }
                return MockResponse().setBody(state).setBodyDelay(100, TimeUnit.MILLISECONDS)
            }
        }
        server.start()
    }
    @After fun stop() = server.shutdown()

    @Test fun fromReceiptsThenChosen() {
        val api = Api(server.url("/").toString(), "test")
        ui.setContent { UsualStoreSection(api, listOf(StoreInfo("r", "1", "רמי לוי"), StoreInfo("b", "9", "סופר ברקת"))) }
        ui.waitUntilAtLeastOneExists(hasText("רמי לוי, לפי הקבלות שלכם"), 15_000)
        ui.onNodeWithText("שינוי").performClick()
        ui.onNodeWithText("סופר ברקת").performClick()
        ui.waitUntilAtLeastOneExists(hasText("סופר ברקת"), 15_000)
        assertEquals("""{"store":"b:9"}""", sent)
    }
}
