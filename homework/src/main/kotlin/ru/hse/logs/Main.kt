package ru.hse.logs

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.seconds

fun main(args: Array<String>) {
    if (args.contentEquals(arrayOf("--help"))) {
        println(usage)
        return
    }
    try {
        val options = parseOptions(args)
        runDemo(options)
    } catch (_: CancellationException) {
        return
    } catch (failure: Exception) {
        System.err.println("Ошибка: ${failure.message}")
        exitProcess(1)
    }
}

private data class Options(
    val demo: String,
    val path: String,
    val url: String,
    val reportPath: String?,
)

private val usage = """
    Потоковый анализатор логов
    Использование: [--demo file|follow|http|combined] [--file PATH] [--url URL] [--report-file PATH]
    По умолчанию: --demo file --file homework/examples/application.ndjson --url http://127.0.0.1:8080/logs
    --report-file направляет отчёт по числу записей в файл JSON Lines
    --help выводит справку
""".trimIndent()

private fun parseOptions(args: Array<String>): Options {
    val allowed = setOf("--demo", "--file", "--url", "--report-file")
    val values = mutableMapOf<String, String>()
    for (index in args.indices step 2) {
        val key = args[index]
        require(key in allowed) { "Неизвестный параметр '$key'. Используй --help" }
        val value = args.getOrNull(index + 1)
        require(value != null && !value.startsWith("--")) { "Для $key требуется значение" }
        require(values.putIfAbsent(key, value) == null) { "Параметр $key задан повторно" }
    }
    val demo = values["--demo"] ?: "file"
    require(demo in setOf("file", "follow", "http", "combined")) { "Неизвестный пример '$demo'. Используй --help" }
    return Options(
        demo,
        values["--file"] ?: "homework/examples/application.ndjson",
        values["--url"] ?: "http://127.0.0.1:8080/logs",
        values["--report-file"],
    )
}

private fun runDemo(options: Options) = runBlocking {
    val job = coroutineContext.job
    val stopped = CountDownLatch(1)
    val hook = Thread({
        job.cancel()
        stopped.await(5, TimeUnit.SECONDS)
    }, "log-analyzer-shutdown")
    val runtime = Runtime.getRuntime()
    runtime.addShutdownHook(hook)
    try {
        runLogAnalyzer(demoSources(options), demoAnalyzers(), demoReports(options))
    } finally {
        stopped.countDown()
        try {
            runtime.removeShutdownHook(hook)
        } catch (_: IllegalStateException) {
        }
    }
}

private fun demoSources(options: Options) = sources {
    if (options.demo != "http") {
        file("application") {
            path = options.path
            mode = if (options.demo == "follow") FOLLOW else ONCE
            invalid = SKIP
        }
    }
    if (options.demo in setOf("http", "combined")) {
        http("billing") {
            url = options.url
            poll = 1.seconds
            timeout = 5.seconds
            retry {
                attempts = 3
                delay = 1.seconds
            }
            maxResponseBytes = 1_048_576
            invalid = FAIL
        }
    }
}

private fun demoAnalyzers() = analyzers {
    analyzer("errors") {
        on("count-errors") { R.stringOrNull("level") == "ERROR" } action {
            countBy("services", R.string("service"))
        }
        END {
            report("services")
        }
    }
    analyzer("slow_requests") {
        val total = variable("total", 0L)
        BEGIN {
            print("Starting slow request analysis")
        }
        on("slow") {
            (R.numberOrNull("duration") ?: 0.0) >= 1000.0
        } action {
            total.value += 1
            print(R["timestamp"], R["service"], R["message"])
        }
        END {
            print("Slow requests:", total.value)
        }
    }
}

private fun demoReports(options: Options) = reports {
    report("statistics") {
        analyzers(ALL)
        every(2.seconds)
        stderr()
    }
    report("slow_progress") {
        analyzers("slow_requests")
        variables("total")
        afterEach(2)
        val path = options.reportPath
        if (path == null) stderr() else file(path)
    }
}
