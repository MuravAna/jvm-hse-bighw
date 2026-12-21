package ru.hse.logs

import java.io.OutputStream
import java.net.http.HttpClient
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.selectUnbiased
import kotlinx.coroutines.withContext

suspend fun runLogAnalyzer(
    sources: Sources,
    analyzers: Analyzers,
    reports: Reports = reports {},
    stdout: OutputStream = System.out,
    stderr: OutputStream = System.err,
) {
    val inputs = sources.validate()
    val analyzersToRun = analyzers.validate()
    val reportPlans = reports.validate(analyzersToRun, inputs.filterIsInstance<FileInput>())
    Output(stdout, stderr).use { output ->
        output.open(reportPlans.map { it.destination })
        val client = if (inputs.any { it is HttpInput }) HttpClient.newHttpClient() else null
        try {
            execute(inputs, analyzersToRun, reportPlans, client, output)
        } finally {
            if (client != null) withContext(NonCancellable + Dispatchers.IO) {
                client.shutdownNow()
                client.close()
            }
        }
    }
}

private suspend fun execute(
    inputs: List<Input>,
    analyzers: List<AnalyzerSpec>,
    reports: List<ReportPlan>,
    client: HttpClient?,
    output: Output,
) = coroutineScope {
    val incoming = Channel<Record>(32)
    val initialized = analyzers.associate { it.name to CompletableDeferred<Unit>() }
    val drained = analyzers.associate { it.name to CompletableDeferred<Unit>() }
    val finish = CompletableDeferred<Unit>()
    val periodicActive = AtomicBoolean(true)
    val workers = analyzers.associate { spec ->
        val counted = reports.filter { it.trigger is AfterEach && spec.name in it.analyzers }
        spec.name to AnalyzerWorker(spec, counted, output, periodicActive)
    }
    val jobs = workers.map { (name, worker) ->
        launch(Dispatchers.Default) {
            worker.begin()
            initialized.getValue(name).complete(Unit)
            worker.process()
            drained.getValue(name).complete(Unit)
            finish.await()
            worker.end()
        }
    }
    for (ready in initialized.values) ready.await()

    val timers = reports.mapNotNull { report ->
        val trigger = report.trigger as? Every ?: return@mapNotNull null
        if (report.analyzers.isEmpty()) return@mapNotNull null
        launch {
            while (true) {
                delay(trigger.duration)
                for (name in report.analyzers) {
                    output.awaitAvailability()
                    if (!periodicActive.get()) return@launch
                    workers.getValue(name).request(report)
                }
            }
        }
    }

    val reader = launch {
        coroutineScope {
            for (input in inputs) launch { input.read(client, output, incoming::send) }
        }
        periodicActive.set(false)
        timers.forEach(Job::cancel)
        incoming.close()
    }

    for (record in incoming) {
        for (worker in workers.values) worker.records.send(record)
    }
    for (worker in workers.values) worker.records.close()
    reader.join()
    timers.joinAll()
    for (done in drained.values) done.await()
    finish.complete(Unit)
    jobs.joinAll()
}

private data class SnapshotRequest(val report: ReportPlan, val complete: CompletableDeferred<Unit>)

private class AnalyzerWorker(
    private val spec: AnalyzerSpec,
    private val counted: List<ReportPlan>,
    private val output: Output,
    private val periodicActive: AtomicBoolean,
) {
    private val state = AnalyzerState(spec)
    private val lifecycle = Actions(state, output)
    private val snapshots = Channel<SnapshotRequest>(Channel.RENDEZVOUS)
    val records = Channel<Record>(16)

    suspend fun request(report: ReportPlan) {
        val complete = CompletableDeferred<Unit>()
        snapshots.send(SnapshotRequest(report, complete))
        complete.await()
    }

    suspend fun begin() {
        for ((index, block) in spec.begin.withIndex()) {
            userCode("BEGIN #${index + 1}") { lifecycle.block() }
        }
    }

    suspend fun end() {
        for ((index, block) in spec.end.withIndex()) {
            userCode("END #${index + 1}") { lifecycle.block() }
        }
    }

    suspend fun process() {
        while (true) {
            currentCoroutineContext().ensureActive()
            val active = selectUnbiased {
                snapshots.onReceive { request ->
                    output.snapshot(request.report.destination) {
                        if (periodicActive.get()) state.snapshot(request.report) else null
                    }
                    request.complete.complete(Unit)
                    true
                }
                records.onReceiveCatching { received ->
                    val record = received.getOrNull() ?: return@onReceiveCatching false
                    processRecord(record)
                    true
                }
            }
            if (!active) return
        }
    }

    private suspend fun processRecord(record: Record) {
        output.awaitAvailability()
        val condition = Condition(record, state)
        val actions = RecordActions(record, state, output)
        for (rule in spec.rules) {
            val stage = "правило '${rule.name}'"
            val matches = userCode("$stage, условие", record) { rule.condition.invoke(condition) }
            if (matches) userCode("$stage, действие", record) { rule.actions.single().invoke(actions) }
        }
        state.processed = Math.incrementExact(state.processed)
        for (report in counted) {
            val count = (report.trigger as AfterEach).count
            if (state.processed % count == 0L) {
                output.snapshot(report.destination) { state.snapshot(report) }
            }
        }
    }

    private suspend fun <T> userCode(stage: String, record: Record? = null, block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        try {
            return block()
        } catch (failure: Throwable) {
            if (failure is CancellationException) currentCoroutineContext().ensureActive()
            throw AnalyzerExecutionException(spec.name, stage, record, failure)
        }
    }
}

internal class AnalyzerExecutionException(
    analyzer: String,
    stage: String,
    record: Record?,
    failure: Throwable,
) : IllegalStateException(
    buildString {
        append("Анализатор '$analyzer', $stage")
        if (record != null) {
            append(", источник '${record.source}', запись ${record.number}")
            record.line?.let { append(", строка $it") }
        }
        append(". ${failure.message}")
    },
    failure,
)
