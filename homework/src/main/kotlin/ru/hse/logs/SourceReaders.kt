package ru.hse.logs

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodySubscriber
import java.net.http.HttpResponse.BodySubscribers
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.util.concurrent.Flow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.time.Duration.Companion.milliseconds

internal suspend fun Input.read(
    client: HttpClient?,
    output: Output,
    emit: suspend (Record) -> Unit,
) {
    val receiver = RecordReceiver(this, output, emit)
    try {
        when (this) {
            is FileInput -> readFile(receiver)
            is HttpInput -> readHttp(checkNotNull(client), receiver)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        throw IOException("Источник '$name': ${failure.message}", failure)
    }
}

private class RecordReceiver(
    private val source: Input,
    private val output: Output,
    private val emit: suspend (Record) -> Unit,
) {
    private var number = 0L

    suspend fun receive(line: Long? = null, fields: () -> Map<String, FieldValue>) {
        currentCoroutineContext().ensureActive()
        number = Math.incrementExact(number)
        val parsed = try {
            fields()
        } catch (failure: IllegalArgumentException) {
            invalid(line, failure)
            return
        } catch (failure: CharacterCodingException) {
            invalid(line, failure)
            return
        }
        emit(Record(parsed, source.name, number, line))
    }

    private suspend fun invalid(line: Long?, cause: Exception) {
        val location = if (line == null) "запись $number" else "строка $line, запись $number"
        val message = "$location: некорректная запись. ${cause.message ?: "Некорректная кодировка UTF-8"}"
        when (source.invalid) {
            InvalidPolicy.FAIL -> throw IllegalArgumentException(message, cause)
            InvalidPolicy.SKIP -> output.line(Stderr, "Источник '${source.name}', $message")
        }
    }
}

private fun utf8(bytes: ByteArray): String = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()

private suspend fun FileInput.readFile(receiver: RecordReceiver) = withContext(Dispatchers.IO) {
    Files.newInputStream(path).use { stream ->
        val buffer = ByteArray(8192)
        var pending = ByteArrayOutputStream()
        var line = 0L
        while (true) {
            ensureActive()
            val count = stream.read(buffer)
            if (count < 0) {
                if (mode == ONCE) {
                    if (pending.size() > 0) {
                        receiver.receive(line + 1) { parseFields(parseJson(utf8(pending.toByteArray()))) }
                    }
                    break
                }
                delay(100.milliseconds)
                continue
            }
            var start = 0
            for (index in 0 until count) {
                if (buffer[index] == '\n'.code.toByte()) {
                    pending.write(buffer, start, index - start)
                    line = Math.incrementExact(line)
                    receiver.receive(line) { parseFields(parseJson(utf8(pending.toByteArray()))) }
                    if (pending.size() > buffer.size) pending = ByteArrayOutputStream() else pending.reset()
                    start = index + 1
                }
            }
            pending.write(buffer, start, count - start)
        }
    }
}

private data class Page(val records: JsonArray, val cursor: String?, val done: Boolean)

private fun parsePage(bytes: ByteArray): Page {
    val root = try {
        parseJson(utf8(bytes))
    } catch (failure: CharacterCodingException) {
        throw IllegalArgumentException("Некорректный конверт HTTP: невалидный UTF-8", failure)
    } catch (failure: IllegalArgumentException) {
        throw IllegalArgumentException("Некорректный конверт HTTP: ${failure.message}", failure)
    }
    require(root is JsonObject) { "Некорректный конверт HTTP: ожидается JSON-объект" }
    val records = root["records"] as? JsonArray
    requireNotNull(records) { "Некорректный конверт HTTP: records должен быть массивом" }
    val done = root["done"]
    require(done is JsonPrimitive && !done.isString && done.content in setOf("true", "false")) {
        "Некорректный конверт HTTP: done должен быть Boolean"
    }
    val finished = done.content == "true"
    val cursor = root["nextCursor"]
    require(cursor is JsonPrimitive && (cursor.isString || finished && cursor == JsonNull)) {
        "Некорректный конверт HTTP: nextCursor должен быть строкой, при done=true допустим null"
    }
    return Page(records, if (cursor.isString) cursor.content else null, finished)
}

private suspend fun HttpInput.readHttp(client: HttpClient, receiver: RecordReceiver) {
    var cursor: String? = null
    while (true) {
        cursor = readPage(client, cursor, receiver) ?: return
        delay(poll)
    }
}

private suspend fun HttpInput.readPage(client: HttpClient, cursor: String?, receiver: RecordReceiver): String? {
    val page = parsePage(fetch(client, cursor))
    for (element in page.records) {
        receiver.receive { parseFields(element) }
    }
    return if (page.done) null else checkNotNull(page.cursor)
}

private suspend fun HttpInput.fetch(client: HttpClient, cursor: String?): ByteArray {
    val request = HttpRequest.newBuilder(cursorUrl(cursor)).GET().build()
    var repeats = 0
    while (true) {
        try {
            return withTimeoutOrNull(timeout) {
                client.sendAsync(request) { info ->
                    if (info.statusCode() != 200) throw HttpStatus(info.statusCode())
                    val declared = info.headers().firstValueAsLong("Content-Length")
                    if (declared.isPresent && declared.asLong > maxResponseBytes) {
                        throw ResponseTooLarge(maxResponseBytes)
                    }
                    LimitedBody(maxResponseBytes)
                }.await().body()
            } ?: throw IOException("Истёк HTTP-тайм-аут $timeout")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            val causes = generateSequence<Throwable>(failure) { it.cause }
            val protocolFailure = causes.firstOrNull { it is HttpStatus || it is ResponseTooLarge }
            val retryable = when (protocolFailure) {
                is HttpStatus -> protocolFailure.code == 429 || protocolFailure.code in 500..599
                is ResponseTooLarge -> false
                else -> causes.any { it is IOException }
            }
            val reason = protocolFailure ?: failure
            if (!retryable) throw reason
            if (repeats == retry.attempts) {
                throw IOException("Исчерпаны повторы HTTP ($repeats). ${reason.message}", failure)
            }
            repeats++
            delay(retry.delay)
        }
    }
}

private fun HttpInput.cursorUrl(cursor: String?): URI {
    if (cursor == null) return url
    val separator = if (url.rawQuery == null) "?" else if (url.rawQuery.isEmpty()) "" else "&"
    val encoded = URLEncoder.encode(cursor, Charsets.UTF_8).replace("+", "%20")
    return URI.create("${url.toASCIIString()}${separator}cursor=$encoded")
}

private class HttpStatus(val code: Int) : Exception("HTTP $code")

private class ResponseTooLarge(limit: Int) : Exception("Размер HTTP-ответа превышает maxResponseBytes ($limit байт)")

private class LimitedBody(
    private val limit: Int,
    private val delegate: BodySubscriber<ByteArray> = BodySubscribers.ofByteArray(),
) : BodySubscriber<ByteArray> by delegate {
    private lateinit var subscription: Flow.Subscription
    private var received = 0
    private var exceeded = false

    override fun onSubscribe(subscription: Flow.Subscription) {
        this.subscription = subscription
        delegate.onSubscribe(subscription)
    }

    override fun onNext(items: List<ByteBuffer>) {
        if (exceeded) return
        for (buffer in items) {
            val size = buffer.remaining()
            if (size > limit - received) {
                exceeded = true
                delegate.onError(ResponseTooLarge(limit))
                subscription.cancel()
                return
            }
            received += size
        }
        delegate.onNext(items)
    }

    override fun onComplete() {
        if (!exceeded) delegate.onComplete()
    }

    override fun onError(throwable: Throwable) {
        if (!exceeded) delegate.onError(throwable)
    }
}
