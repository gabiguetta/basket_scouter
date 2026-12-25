package com.salesfinder.app.data

import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The store list shared by a household's phones. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class HouseholdSyncTest {
    private val server = MockWebServer()
    private var shared = "null"
    private val settings = Settings(ApplicationProvider.getApplicationContext())
    private val api by lazy { Api(server.url("/").toString(), "dev") }
    private val mine = setOf("a:1", "b:2")

    @Before fun start() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "PUT") shared = Regex("\\[.*]").find(request.body.readUtf8())!!.value
                return MockResponse().setBody("""{"in_household":true,"members":2,"stores":$shared}""")
            }
        }
        server.start()
    }
    @After fun stop() { HouseholdSync.status = null; server.shutdown() }

    @Test fun theOtherPhonesStoreIsTakenNotUndone() = runBlocking {
        shared = """["a:1","b:2","new:3"]"""
        settings.setFavorites(mine)
        HouseholdSync.pull(api, settings, mine)
        assertEquals(setOf("a:1", "b:2", "new:3"), settings.favorites.first())
        assertEquals("""["a:1","b:2","new:3"]""", shared)
    }

    @Test fun aNewHouseholdStartsWithThisPhonesStores() = runBlocking {
        HouseholdSync.pull(api, settings, mine)
        assertEquals("""["a:1","b:2"]""", shared)
    }
}
