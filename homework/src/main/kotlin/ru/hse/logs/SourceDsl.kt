package ru.hse.logs

import java.net.URI
import java.net.URLDecoder
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@DslMarker
annotation class LogDsl

enum class FileMode { ONCE, FOLLOW }
enum class InvalidPolicy { FAIL, SKIP }

val ONCE = FileMode.ONCE
val FOLLOW = FileMode.FOLLOW
val FAIL = InvalidPolicy.FAIL
val SKIP = InvalidPolicy.SKIP

class Sources internal constructor(internal val specs: List<SourceSpec>)

fun sources(block: SourcesBuilder.() -> Unit): Sources =
    SourcesBuilder().apply(block).build()

@LogDsl
class SourcesBuilder internal constructor() {
    private val sources = mutableListOf<SourceSpec>()

    fun file(name: String, block: FileSourceBuilder.() -> Unit) {
        sources += FileSourceBuilder().apply(block).build(name)
    }

    fun http(name: String, block: HttpSourceBuilder.() -> Unit) {
        sources += HttpSourceBuilder().apply(block).build(name)
    }

    internal fun build() = Sources(sources.toList())
}

@LogDsl
class FileSourceBuilder internal constructor() {
    var path: String? = null
    var mode: FileMode = ONCE
    var invalid: InvalidPolicy = FAIL

    internal fun build(name: String) = FileSpec(name, path, mode, invalid)
}

@LogDsl
class HttpSourceBuilder internal constructor() {
    var url: String? = null
    var poll: Duration = 2.seconds
    var timeout: Duration = 5.seconds
    var maxResponseBytes: Int = 1_048_576
    var invalid: InvalidPolicy = FAIL
    private var retry = RetrySpec(0, 1.seconds)

    fun retry(block: RetryBuilder.() -> Unit) {
        retry = RetryBuilder().apply(block).build()
    }

    internal fun build(name: String) = HttpSpec(name, url, poll, timeout, maxResponseBytes, invalid, retry)
}

@LogDsl
class RetryBuilder internal constructor() {
    var attempts: Int = 0
    var delay: Duration = 1.seconds

    internal fun build() = RetrySpec(attempts, delay)
}

internal sealed interface SourceSpec {
    val name: String
}

internal data class FileSpec(
    override val name: String,
    val path: String?,
    val mode: FileMode,
    val invalid: InvalidPolicy,
) : SourceSpec

internal data class HttpSpec(
    override val name: String,
    val url: String?,
    val poll: Duration,
    val timeout: Duration,
    val maxResponseBytes: Int,
    val invalid: InvalidPolicy,
    val retry: RetrySpec,
) : SourceSpec

internal data class RetrySpec(val attempts: Int, val delay: Duration)

internal sealed interface Input {
    val name: String
    val invalid: InvalidPolicy
}

internal data class FileInput(
    override val name: String,
    val path: Path,
    val mode: FileMode,
    override val invalid: InvalidPolicy,
) : Input

internal data class HttpInput(
    override val name: String,
    val url: URI,
    val poll: Duration,
    val timeout: Duration,
    val maxResponseBytes: Int,
    override val invalid: InvalidPolicy,
    val retry: RetrySpec,
) : Input

internal fun Sources.validate(): List<Input> {
    validateNames(specs.map { it.name }, "Источник")
    return specs.map { spec ->
        val label = "Источник '${spec.name}'"
        when (spec) {
            is FileSpec -> FileInput(spec.name, configuredPath(spec.path, "$label, path"), spec.mode, spec.invalid)
            is HttpSpec -> {
                requirePositiveInterval(spec.poll, "$label, poll")
                requirePositiveInterval(spec.timeout, "$label, timeout")
                requirePositiveInterval(spec.retry.delay, "$label, retry.delay")
                require(spec.retry.attempts >= 0) { "$label, retry.attempts: ожидается число не меньше 0" }
                require(spec.maxResponseBytes > 0) { "$label, maxResponseBytes: ожидается положительный размер" }
                HttpInput(
                    spec.name,
                    httpUrl(spec.url, label),
                    spec.poll,
                    spec.timeout,
                    spec.maxResponseBytes,
                    spec.invalid,
                    spec.retry,
                )
            }
        }
    }
}

private fun httpUrl(text: String?, label: String): URI {
    require(!text.isNullOrBlank()) { "$label, url: нужен HTTP(S) URL" }
    try {
        val uri = URI(text)
        val scheme = uri.scheme?.lowercase()
        require(scheme in setOf("http", "https") && uri.host != null && uri.fragment == null)
        require(uri.port == -1 || uri.port in 1..65535)
        require(uri.rawQuery.orEmpty().split('&').none {
            URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) == "cursor"
        })
        return uri
    } catch (failure: Exception) {
        throw IllegalArgumentException("$label, url: некорректный HTTP(S) URL '$text'", failure)
    }
}
