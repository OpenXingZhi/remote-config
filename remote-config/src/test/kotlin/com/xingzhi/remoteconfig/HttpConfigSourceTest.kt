package com.xingzhi.remoteconfig

import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.jupiter.api.Test

class HttpConfigSourceTest {
    @Test
    fun `follows a cross-path 302 and returns the YAML body`() = runTest {
        MockWebServer().use { server ->
            server.respond { path ->
                when {
                    path.endsWith("/final.yml.asc") ->
                        MockResponse().setBody("-----BEGIN PGP SIGNATURE-----\n")
                    path.endsWith(".yml.asc") ->
                        MockResponse()
                            .setResponseCode(302)
                            .addHeader("Location", "/final.yml.asc")
                            .setBody("<a href=\"/final.yml.asc\">Found</a>.")
                    path.endsWith("/final.yml") ->
                        MockResponse().setBody("revision: 1\n")
                    else ->
                        MockResponse()
                            .setResponseCode(302)
                            .addHeader("Location", "/final.yml")
                            .setBody("<a href=\"/final.yml\">Found</a>.")
                }
            }

            val source = HttpConfigSource(
                contentUri = { URI(server.url("$it.yml").toString()) },
                signatureUri = { URI(server.url("$it.yml.asc").toString()) },
            )

            val snapshot = source.fetch("28C2A3132F230D61")

            assertEquals("revision: 1\n", snapshot.content.decodeToString())
            assertEquals(
                "-----BEGIN PGP SIGNATURE-----\n",
                snapshot.signature?.decodeToString(),
            )
            assertEquals(4, server.requestCount)
        }
    }

    @Test
    fun `HTTP 404 is NotFound without putting the URL in the exception message`() = runTest {
        MockWebServer().use { server ->
            server.respond { MockResponse().setResponseCode(404).setBody("Not Found") }

            val source = HttpConfigSource(
                contentUri = { URI(server.url("$it.yml").toString()) },
                signatureUri = { URI(server.url("$it.yml.asc").toString()) },
            )

            val error = assertFailsWith<RemoteConfigException.NotFound> {
                source.fetch("28C2A3132F230D61")
            }

            assertFalse(error.message!!.contains("http", ignoreCase = true))
            assertFalse(error.message!!.contains("404"))
            assertFalse(error.message!!.contains("28C2A3132F230D61"))
        }
    }

    @Test
    fun `HTTP 404 on the signature file is SignatureNotFound`() = runTest {
        MockWebServer().use { server ->
            server.respond { path ->
                if (path.endsWith(".asc")) {
                    MockResponse().setResponseCode(404).setBody("Not Found")
                } else {
                    MockResponse().setBody("revision: 1\n")
                }
            }

            val source = HttpConfigSource(
                contentUri = { URI(server.url("$it.yml").toString()) },
                signatureUri = { URI(server.url("$it.yml.asc").toString()) },
            )

            val error = assertFailsWith<RemoteConfigException.SignatureNotFound> {
                source.fetch("28C2A3132F230D61")
            }

            assertFalse(error.message!!.contains("http", ignoreCase = true))
            assertFalse(error.message!!.contains("404"))
            assertFalse(error.message!!.contains("yml.asc"))
        }
    }

    @Test
    fun `non-404 HTTP failures become FetchFailed and preserve technical cause`() = runTest {
        MockWebServer().use { server ->
            server.respond { path ->
                if (path.endsWith(".asc")) {
                    MockResponse().setBody("sig")
                } else {
                    MockResponse().setResponseCode(503).setBody("unavailable")
                }
            }

            val source = HttpConfigSource(
                contentUri = { URI(server.url("$it.yml").toString()) },
                signatureUri = { URI(server.url("$it.yml.asc").toString()) },
            )

            val error = assertFailsWith<RemoteConfigException.FetchFailed> {
                source.fetch("device")
            }

            assertTrue(error.cause?.message.orEmpty().contains("503"))
        }
    }

    @Test
    fun `fetches the document and signature concurrently`() = runBlocking {
        val startedNanos = ConcurrentHashMap<String, Long>()
        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    startedNanos[path] = System.nanoTime()
                    Thread.sleep(300)
                    return if (path.endsWith(".asc")) {
                        MockResponse().setBody("sig\n")
                    } else {
                        MockResponse().setBody("revision: 1\n")
                    }
                }
            }
            val source = HttpConfigSource(
                contentUri = { URI(server.url("$it.yml").toString()) },
                signatureUri = { URI(server.url("$it.yml.asc").toString()) },
            )

            val snapshot = source.fetch("device")

            assertEquals("revision: 1\n", snapshot.content.decodeToString())
            assertEquals("sig\n", snapshot.signature?.decodeToString())
            val starts = startedNanos.values.sorted()
            assertEquals(2, starts.size)
            assertTrue(starts[1] - starts[0] < 250_000_000L)
        }
    }

    @Test
    fun `cancelling fetch aborts the in-flight request`() = runBlocking {
        MockWebServer().use { server ->
            val source = HttpConfigSource(
                contentUri = { URI(server.url("$it.yml").toString()) },
                signatureUri = { URI(server.url("$it.yml.asc").toString()) },
            )
            val job = launch(Dispatchers.IO) {
                source.fetch("device")
            }
            try {
                assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
                withTimeout(2_000) {
                    job.cancelAndJoin()
                }
            } finally {
                job.cancel()
            }
        }
    }
}

class OkHttpFetcherTest {
    @Test
    fun `returns the response body`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setBody("-----BEGIN PGP PUBLIC KEY BLOCK-----\n"))
            val fetcher = OkHttpFetcher()

            val bytes = fetcher.get(URI(server.url("/chuxubank.gpg").toString()))

            assertEquals("-----BEGIN PGP PUBLIC KEY BLOCK-----\n", bytes.decodeToString())
        }
    }

    @Test
    fun `HTTP 404 is a transport failure not NotFound`() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404).setBody("missing"))
            val fetcher = OkHttpFetcher()

            val error = assertFailsWith<IllegalStateException> {
                fetcher.get(URI(server.url("/missing.gpg").toString()))
            }

            assertTrue(error.message!!.contains("404"))
        }
    }
}

private fun MockWebServer.respond(handler: (String) -> MockResponse) {
    dispatcher = object : Dispatcher() {
        override fun dispatch(request: RecordedRequest): MockResponse =
            handler(request.path.orEmpty())
    }
}
