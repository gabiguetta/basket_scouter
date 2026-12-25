package com.salesfinder.app.data

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test

/** The server is briefly unavailable, e.g. just after the PC wakes up. */
class RetryUnavailableTest {
    private val server = MockWebServer()
    @Before fun start() = server.start()
    @After fun stop() = server.shutdown()
    private fun answer(vararg codes: Int) = codes.forEach { server.enqueue(MockResponse().setResponseCode(it).setBody("[]")) }
    private val api get() = Api(server.url("/").toString(), "test")

    @Test fun readingAsksAgain() {
        answer(502, 503, 200)
        assertEquals(0, runBlocking { api.stores() }.size)
        assertEquals(3, server.requestCount)
    }

    @Test fun givesUpInPlainWords() {
        answer(502, 502, 502)
        val e = assertThrows(ApiException::class.java) { runBlocking { api.stores() } }
        assertEquals("השרת לא זמין כרגע. נסו שוב בעוד רגע.", e.message)
        assertEquals(3, server.requestCount)
    }

    @Test fun otherErrorsAndChangesAreNotRepeated() {
        answer(500, 502)
        assertThrows(ApiException::class.java) { runBlocking { api.stores() } }
        assertThrows(ApiException::class.java) { runBlocking { api.deleteReceipt(1) } }
        assertEquals(2, server.requestCount)
    }
}
