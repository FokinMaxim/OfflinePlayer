package com.example.offlineplayer.network

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException

/**
 * Настоящие Retrofit и OkHttp против локального поддельного сервера: проверяем, какие запросы
 * уходят (пути, заголовки, тело) и как разбираются ответы и ошибки.
 */
class RemoteMediaApiTest {

    private val server = MockWebServer()
    private lateinit var api: RemoteMediaApi

    private val obj = StorageObjectDto("id-1", JsonPrimitive("x"), 10, 20, "phone")
    private val objJson = """{"id":"id-1","payload":"x","created_at":10,"changed_at":20,"last_updated_by":"phone"}"""

    @Before
    fun setUp() {
        server.start()
        val config = ServerConfig(baseUrl = server.url("/todo/").toString(), token = "test-token", logTraffic = false)
        api = RemoteMediaApi(createHiveApi(config.baseUrl, createHiveHttpClient(config)))
    }

    @After
    fun tearDown() = server.shutdown()

    private fun json(body: String, code: Int = 200) = MockResponse().setResponseCode(code).setBody(body)
    private fun objects(revision: Long) = json("""{"status":"ok","objects":[$objJson],"revision":$revision}""")
    private fun patched(revision: Long, results: String = """{"id":"id-1","action":"kept","object":$objJson}""") =
        json("""{"status":"ok","results":[$results],"revision":$revision}""")

    @Test
    fun `first sync reads the revision, then patches with it and the token`() = runTest {
        server.enqueue(objects(revision = 42))
        server.enqueue(patched(revision = 43))

        val result = api.sync(listOf(obj))

        val get = server.takeRequest()
        assertEquals("GET", get.method)
        assertEquals("/todo/objects", get.path)                                  // путь без ведущего слеша склеился верно
        assertEquals("Bearer test-token", get.getHeader("Authorization"))

        val patch = server.takeRequest()
        assertEquals("PATCH", patch.method)
        assertEquals("42", patch.getHeader(REVISION_HEADER))
        assertTrue(patch.body.readUtf8().contains(""""changed_at":20"""))
        assertEquals(listOf(obj), result)
    }

    @Test
    fun `next sync uses the revision from the previous answer without GET`() = runTest {
        server.enqueue(objects(revision = 42))
        server.enqueue(patched(revision = 43))
        server.enqueue(patched(revision = 44))

        api.sync(listOf(obj))
        api.sync(listOf(obj))

        server.takeRequest(); server.takeRequest()
        val second = server.takeRequest()
        assertEquals("PATCH", second.method)
        assertEquals("43", second.getHeader(REVISION_HEADER))
    }

    @Test
    fun `unsynchronizedData becomes OutdatedRevisionException`() = runTest {
        server.enqueue(objects(revision = 42))
        server.enqueue(json("""{"errors":["unsynchronizedData"]}""", code = 400))

        try {
            api.sync(listOf(obj))
            fail("OutdatedRevisionException expected")
        } catch (e: OutdatedRevisionException) {
            // ожидаемо: собирать список заново — дело репозитория
        }
    }

    @Test
    fun `fetchAll revision is used by the following sync`() = runTest {
        server.enqueue(objects(revision = 7))
        server.enqueue(patched(revision = 8))

        api.fetchAll()
        api.sync(listOf(obj))

        server.takeRequest()
        assertEquals("7", server.takeRequest().getHeader(REVISION_HEADER))
    }

    @Test
    fun `removed objects and old tombstones are not in the result`() = runTest {
        server.enqueue(objects(revision = 1))
        server.enqueue(
            patched(
                revision = 2,
                results = """{"id":"id-1","action":"added","object":$objJson},""" +
                    """{"id":"id-2","action":"removed","object":${objJson.replace("id-1", "id-2")}},""" +
                    """{"id":"id-3","action":"kept","object":null}"""
            )
        )

        assertEquals(listOf("id-1"), api.sync(listOf(obj)).map { it.id })
    }

    @Test
    fun `401 becomes AuthException`() = runTest {
        server.enqueue(json("""{"errors":["Unauthorized"]}""", code = 401))

        try {
            api.fetchAll()
            fail("AuthException expected")
        } catch (e: AuthException) {
            // ожидаемо
        }
    }

    @Test
    fun `server error keeps the code and the reason from the body`() = runTest {
        server.enqueue(json("""{"errors":["boom"]}""", code = 500))

        try {
            api.fetchAll()
            fail("ServerException expected")
        } catch (e: ServerException) {
            assertEquals(500, e.code)
            assertEquals("boom", e.reason)
        }
    }

    @Test
    fun `unexpected json becomes IOException, not a crash`() = runTest {
        server.enqueue(json("""{"something":"else"}"""))

        try {
            api.fetchAll()
            fail("IOException expected")
        } catch (e: IOException) {
            assertTrue(e !is ServerException)
        }
    }
}
