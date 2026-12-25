package com.salesfinder.app.ui

import android.app.Application
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performTextInput
import com.salesfinder.app.data.Api
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** A slow search that was replaced by a newer one must not write its cancellation over the newer one's results. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "iw-w411dp-h914dp", application = Application::class)
class SearchRaceTest {
    @get:Rule val ui = createComposeRule()

    @Test
    fun aReplacedSearchLeavesNoError() {
        val asked = AtomicInteger()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody("[]").setHeader("Content-Type", "application/json")
                    .setHeadersDelay(if (asked.incrementAndGet() == 1) 1500 else 50, TimeUnit.MILLISECONDS)
        }
        server.start()
        ui.setContent { SearchScreen(Api(server.url("/").toString(), "t"), emptySet(), {}, {}, {}) {} }
        ui.onNode(hasSetTextAction()).performTextInput("קפ")
        ui.mainClock.advanceTimeBy(400)
        Thread.sleep(300)
        ui.onNode(hasSetTextAction()).performTextInput("ה")
        ui.mainClock.advanceTimeBy(400)
        repeat(6) {
            Thread.sleep(500)
            ui.waitForIdle()
            ui.mainClock.advanceTimeBy(50)
            ui.onAllNodesWithText("coroutine", substring = true).assertCountEquals(0)
        }
        server.shutdown()
    }
}
