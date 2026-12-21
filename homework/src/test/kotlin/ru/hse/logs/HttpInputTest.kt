package ru.hse.logs

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class HttpInputTest {
    @Test
    fun `retry preserves cursor and empty page advances to data`() = runBlocking {
        val queries = Collections.synchronizedList(mutableListOf<String?>())
        val count = AtomicInteger()
        val cursor = "страница 1 /+?=&"
        val output = ByteArrayOutputStream()
        val diagnostics = ByteArrayOutputStream()
        withServer({ exchange ->
            val query = exchange.requestURI.rawQuery
            queries += query
            when (count.incrementAndGet()) {
                1 -> exchange.respond(429, "retry")
                2 -> exchange.respond(200, """{"records":[],"nextCursor":"$cursor","done":false}""")
                else -> exchange.respond(200, """{"records":[42,{"id":"ok"}],"nextCursor":null,"done":true}""")
            }
        }) { base ->
            analyze("$base?fixed=1", output, diagnostics)
        }
        assertEquals(3, count.get())
        assertEquals(listOf("fixed=1", "fixed=1"), queries.take(2))
        val encoded = queries.last()!!.substringAfter("fixed=1&cursor=")
        assertEquals(cursor, URLDecoder.decode(encoded, Charsets.UTF_8))
        assertEquals("http\tok\t2\n", output.toString())
        assertTrue(diagnostics.toString().contains("запись 1"))
    }

    @Test
    fun `chunked body is limited during reading without retries`() = runBlocking {
        val count = AtomicInteger()
        withServer({ exchange ->
            count.incrementAndGet()
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write(ByteArray(4096))
        }) { base ->
            val error = assertFailsWith<IOException> {
                analyze(base, limit = 100)
            }
            assertTrue(error.message.orEmpty().contains("maxResponseBytes"))
        }
        assertEquals(1, count.get())
    }

    @Test
    fun `timeout also covers a stalled body`() = runBlocking {
        withServer({ exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.write("{".toByteArray())
            exchange.responseBody.flush()
            Thread.sleep(3000)
        }) { base ->
            val error = assertFailsWith<IOException> {
                analyze(base, timeout = 400.milliseconds, attempts = 0)
            }
            assertTrue(error.message.orEmpty().contains("тайм-аут"))
        }
    }

    @Test
    fun `invalid envelope fails before any records and is not retried`() = runBlocking {
        val count = AtomicInteger()
        val output = ByteArrayOutputStream()
        withServer({ exchange ->
            count.incrementAndGet()
            exchange.respond(200, """{"records":[{"id":"ok"}],"nextCursor":null,"done":"true"}""")
        }) { base ->
            val error = assertFailsWith<IOException> { analyze(base, stdout = output) }
            assertTrue(error.message.orEmpty().contains("done"))
        }
        assertEquals(1, count.get())
        assertEquals(0, output.size())
    }

    private suspend fun analyze(
        endpoint: String,
        stdout: ByteArrayOutputStream = ByteArrayOutputStream(),
        stderr: ByteArrayOutputStream = ByteArrayOutputStream(),
        limit: Int = 1024,
        timeout: Duration = 2.seconds,
        attempts: Int = 2,
    ) {
        runLogAnalyzer(
            sources {
                http("server") {
                    url = endpoint
                    invalid = SKIP
                    poll = 10.milliseconds
                    this.timeout = timeout
                    maxResponseBytes = limit
                    retry {
                        this.attempts = attempts
                        delay = 10.milliseconds
                    }
                }
            },
            analyzers {
                analyzer("http") {
                    on("print") action { print(R.string("id"), R.number) }
                }
            },
            stdout = stdout,
            stderr = stderr,
        )
    }

    private suspend fun withServer(handler: (HttpExchange) -> Unit, test: suspend (String) -> Unit) {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val executor = Executors.newCachedThreadPool()
        server.executor = executor
        server.createContext("/logs") { exchange ->
            exchange.use {
                try {
                    handler(exchange)
                } catch (_: IOException) {
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        try {
            server.start()
            test("http://127.0.0.1:${server.address.port}/logs")
        } finally {
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun HttpExchange.respond(status: Int, text: String) {
        val bytes = text.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.write(bytes)
    }
}
