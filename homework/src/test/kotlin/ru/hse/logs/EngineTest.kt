package ru.hse.logs

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.APPEND
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class EngineTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun `records reach both analyzers in order and state starts fresh on each run`() = runBlocking {
        val input = dir.resolve("application.ndjson")
        Files.writeString(input, "{\"key\":\"z\",\"n\":1}\r\n\n{\"key\":\"a\",\"n\":0}\n{\"key\":\"z\",\"n\":2}")
        val reportPath = dir.resolve("snapshots.jsonl")
        Files.writeString(reportPath, "old output")
        val sources = sources {
            file("application") {
                path = input.toString()
                invalid = SKIP
            }
        }
        val analyzers = analyzers {
            analyzer("filtered") {
                val total = variable("total", 0L)
                BEGIN { total.value = 1 }
                BEGIN { print("start", total.value) }
                on("positive") { R.number("n") > 0 && total.value > 0 } action {
                    total.value++
                    countBy("keys", R.string("key"))
                }
                END { report("keys") }
                END { print("final", total.value) }
            }
            analyzer("all") {
                on("print") action { print(R["n"], R.line, R.number) }
            }
        }
        val reports = reports {
            report("progress") {
                analyzers(ALL)
                afterEach(2)
                file(reportPath.toString())
            }
            report("details") {
                analyzers("filtered")
                variables("total")
                counters("keys", "empty")
                afterEach(2)
                file(dir.resolve("other/../snapshots.jsonl").toString())
            }
        }
        repeat(2) {
            val stdout = ByteArrayOutputStream()
            val stderr = ByteArrayOutputStream()
            runLogAnalyzer(sources, analyzers, reports, stdout, stderr)
            val lines = stdout.lines()
            assertEquals(
                listOf("filtered\tstart\t1", "filtered\tkeys\tz\t2", "filtered\tfinal\t3"),
                lines.filter { it.startsWith("filtered\t") },
            )
            assertEquals(
                listOf("all\t1.0\t1\t1", "all\t0.0\t3\t3", "all\t2.0\t4\t4"),
                lines.filter { it.startsWith("all\t") },
            )
            assertTrue(stderr.toString().contains("строка 2"))
            val snapshots = Files.readAllLines(reportPath).map { parseJson(it).jsonObject }
            assertEquals(3, snapshots.size)
            assertTrue(snapshots.all { it["processed"]?.jsonPrimitive?.content == "2" })
            val detail = snapshots.single { it["report"]?.jsonPrimitive?.content == "details" }
            assertEquals("{\"total\":2}", detail["variables"].toString())
            assertEquals("{\"keys\":{\"z\":1},\"empty\":{}}", detail["counters"].toString())
        }
    }

    @Test
    fun `follow keeps a partial line while periodic snapshots run at idle`() = runBlocking {
        val path = dir.resolve("follow.ndjson")
        val bytes = """{"message":"ё"}""".toByteArray()
        val split = bytes.indexOfFirst { it < 0 } + 1
        Files.write(path, bytes.copyOfRange(0, split))
        val stdout = ByteArrayOutputStream()
        val snapshots = Channel<String>(32)
        val stderr = object : OutputStream() {
            override fun write(b: Int) = error("Expected a complete line")
            override fun write(b: ByteArray, off: Int, len: Int) {
                check(snapshots.trySend(String(b, off, len, Charsets.UTF_8)).isSuccess)
            }
        }
        val job = launch {
            runLogAnalyzer(
                sources {
                    file("live") {
                        this.path = path.toString()
                        mode = FOLLOW
                    }
                },
                analyzers {
                    analyzer("live") {
                        on("show") action { print(R.string("message")) }
                        END { print("end") }
                    }
                },
                reports {
                    report("timer") {
                        analyzers(ALL)
                        every(40.milliseconds)
                        stderr()
                    }
                },
                stdout,
                stderr,
            )
        }
        suspend fun processed(): String =
            parseJson(snapshots.receive()).jsonObject.getValue("processed").jsonPrimitive.content

        try {
            withTimeout(5.seconds) {
                assertEquals("0", processed())
                Files.write(path, bytes.copyOfRange(split, bytes.size), APPEND)
                repeat(3) { assertEquals("0", processed()) }
                Files.writeString(path, "\n", APPEND)
                while (processed() != "1") Unit
            }
        } finally {
            job.cancelAndJoin()
        }
        assertEquals(listOf("live\tё"), stdout.lines())
    }

    @Test
    fun `full output slot backpressures records and preserves every counted snapshot`() = runBlocking {
        val input = dir.resolve("application.ndjson")
        Files.writeString(input, "{}\n".repeat(100))
        val records = AtomicInteger()
        val entered = CompletableDeferred<Unit>()
        val hold = Semaphore(0)
        val snapshots = ByteArrayOutputStream()
        val slow = object : OutputStream() {
            override fun write(b: Int) = error("Expected a complete line")
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (entered.complete(Unit)) hold.acquire()
                snapshots.write(b, off, len)
            }
        }
        val job = launch {
            runLogAnalyzer(
                sources { file("file") { path = input.toString() } },
                analyzers { analyzer("count") { on("all") action { records.incrementAndGet() } } },
                reports {
                    report("count") {
                        analyzers(ALL)
                        afterEach(1)
                        stdout()
                    }
                },
                slow,
            )
        }
        try {
            withTimeout(5.seconds) {
                entered.await()
                assertEquals(1, records.get())
                hold.release()
                job.join()
            }
        } finally {
            hold.release()
            job.cancelAndJoin()
        }
        assertEquals(
            (1..100).toList(),
            snapshots.lines().map { parseJson(it).jsonObject.getValue("processed").jsonPrimitive.content.toInt() },
        )
    }

    @Test
    fun `validation rejects input aliases before opening the report output`() = runBlocking {
        val path = dir.resolve("data.ndjson")
        val alias = dir.resolve("report.jsonl")
        Files.writeString(path, "{}\n")
        Files.createLink(alias, path)
        val error = assertFailsWith<IllegalArgumentException> {
            runLogAnalyzer(
                sources { file("input") { this.path = path.toString() } },
                analyzers { analyzer("all") {} },
                reports {
                    report("collision") {
                        analyzers(ALL)
                        afterEach(1)
                        file(alias.toString())
                    }
                },
            )
        }
        assertTrue(error.message.orEmpty().contains("collision"))
        assertEquals("{}\n", Files.readString(path))
    }

    @Test
    fun `invalid JSON tokens and unescaped controls are skipped per record`() = runBlocking {
        val input = dir.resolve("application.ndjson")
        Files.writeString(
            input,
            listOf(
                """{"n":01}""",
                """{"n":invalid,"n":1}""",
                "{\"n\":\"raw\ttab\"}",
                """{"n":"escaped\ttab"}""",
            ).joinToString("\n"),
        )
        val stdout = ByteArrayOutputStream()
        val stderr = ByteArrayOutputStream()
        runLogAnalyzer(
            sources {
                file("input") {
                    path = input.toString()
                    invalid = SKIP
                }
            },
            analyzers {
                analyzer("show") {
                    on("print") action { print(R.string("n")) }
                }
            },
            stdout = stdout,
            stderr = stderr,
        )
        assertEquals(listOf("show\tescaped\\ttab"), stdout.lines())
        assertEquals(3, stderr.lines().count { it.startsWith("Источник") })
    }

    @Test
    fun `rule failure includes record location and skips end blocks`() = runBlocking {
        val path = dir.resolve("data.ndjson")
        Files.writeString(path, "{\"duration\":\"1500\"}\n")
        val output = ByteArrayOutputStream()
        val cause = assertFailsWith<IllegalStateException> {
            runLogAnalyzer(
                sources {
                    file("input") {
                        this.path = path.toString()
                        invalid = SKIP
                    }
                },
                analyzers {
                    analyzer("bad") {
                        on("mismatch") { R.numberOrNull("duration") != null } action {}
                        END { print("end") }
                    }
                    analyzer("good") {
                        END { print("end") }
                    }
                },
                stdout = output,
            )
        }
        for (detail in listOf("bad", "mismatch", "input", "запись 1", "строка 1", "duration", "число", "строка")) {
            assertTrue(cause.message.orEmpty().contains(detail))
        }
        assertIs<IllegalArgumentException>(cause.cause)
        assertTrue(output.lines().isEmpty())
    }

    private fun ByteArrayOutputStream.lines(): List<String> =
        toString(Charsets.UTF_8).lineSequence().filter(String::isNotEmpty).toList()
}
