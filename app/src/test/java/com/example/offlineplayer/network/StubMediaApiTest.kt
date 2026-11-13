package com.example.offlineplayer.network

import com.example.offlineplayer.testing.media
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class StubMediaApiTest {

    private fun api(failureRate: Double) =
        StubMediaApi(ApiConfig(delayMillis = 800, fetchFailureRate = failureRate), Random(seed = 42))

    @Test
    fun `fetch waits the configured delay and returns an empty server`() = runTest {
        val result = api(failureRate = 0.0).fetchLibrary()

        assertTrue(result.isEmpty())
        assertEquals(800, currentTime)                     // виртуальное время: тест не ждёт по-настоящему
    }

    @Test
    fun `fetch with failure rate 1 always throws IOException`() = runTest {
        try {
            api(failureRate = 1.0).fetchLibrary()
            fail("IOException expected")
        } catch (e: IOException) {
            assertEquals("Сервер недоступен", e.message)
        }
    }

    @Test
    fun `upload and delete never fail`() = runTest {
        val api = api(failureRate = 1.0)
        val m = media("a")

        api.upload(m)
        api.delete(m.id)

        assertEquals(1_600, currentTime)
    }
}
