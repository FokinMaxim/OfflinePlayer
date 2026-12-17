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
import com.example.offlineplayer.data.*
import com.example.offlineplayer.media.DownloadStatus
import com.example.offlineplayer.media.Position
import com.example.offlineplayer.testing.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import java.io.File
import java.time.Instant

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

        val result = api.sync(listOf(obj), api.fetchAll().revision).objects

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

        val first = api.sync(listOf(obj), api.fetchAll().revision)
        api.sync(listOf(obj), first.revision)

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
            api.sync(listOf(obj), api.fetchAll().revision).objects
            fail("OutdatedRevisionException expected")
        } catch (e: OutdatedRevisionException) {
            // ожидаемо: собирать список заново — дело репозитория
        }
    }

    @Test
    fun `fetchAll revision is used by the following sync`() = runTest {
        server.enqueue(objects(revision = 7))
        server.enqueue(patched(revision = 8))

        api.sync(listOf(obj), api.fetchAll().revision).objects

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

        assertEquals(listOf("id-1"), api.sync(listOf(obj), api.fetchAll().revision).objects.map { it.id })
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
    @Test fun `UNDO-01 offline undo then two real GET PATCH cycles preserve UUID file and position`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val video = media("Undo01").copy(downloadStatus = DownloadStatus.Completed,
            localFileName = "local.mp4", position = Position(13, 45))
        val cache = FakeMediaCache(listOf(video))
        val device = File.createTempFile("device", ".id")
        val journal = File.createTempFile("deletions", ".txt")
        val repository = DefaultMediaRepository(cache, api, DeviceIdStore(device, Dispatchers.IO, scope),
            PendingDeletions(journal, Dispatchers.IO), { Instant.ofEpochSecond(2) }, scope)
        try {
            server.enqueue(json("""{"errors":["offline"]}""", 500))
            repository.submit(Intent.Delete(video.id, "token")).await()
            repository.submit(Intent.Restore("token")).await()
            withTimeout(10_000) { repository.syncErrors.first() }
            assertEquals("GET", server.takeRequest().method)
            val item = cache.items.single().toStorageObject("server")
            repeat(2) { index ->
                val revision = 10L + index * 2
                server.enqueue(json(hiveJson.encodeToString(ObjectsResponse(listOf(item, obj), revision))))
                val results = listOf(item, obj).map { PatchResultDto(it.id, "kept", it) }
                server.enqueue(json(hiveJson.encodeToString(PatchResponse(results, revision + 1))))
                repository.refreshFromBackend()
                assertEquals("GET", server.takeRequest().method)
                val patch = server.takeRequest()
                assertEquals(revision.toString(), patch.getHeader(REVISION_HEADER))
                val body = patch.body.readUtf8()
                assertTrue(listOf("local.mp4","downloadStatus","localVersion","positionVersion","generation")
                    .none { it in body })
                assertEquals(setOf(item.id, obj.id), hiveJson.decodeFromString<PatchRequest>(body).objects.map { it.id }.toSet())
                val row = cache.items.single()
                assertEquals(video.id, row.id)
                assertEquals(video.localFileName, row.localFileName)
                assertEquals(video.position, row.position)
                assertEquals(video.downloadStatus, row.downloadStatus)
            }
        } finally {
            scope.cancel()
            device.delete()
            journal.delete()
        }
    }
}
