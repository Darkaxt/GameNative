package app.gamenative.library.canonical

internal enum class ArtworkSchedulerStage { RUNNING, FINISHED, CANCELLED, FAILED }
internal enum class ArtworkSchedulerPhase {
    IDLE, NATIVE_VALIDATION, LOAD_BINDINGS, LOAD_COMPARISONS, WARM_REVALIDATION, PRIME_COMPARISONS,
    LOAD_FEATURE_HASHES, ACQUIRE, NATIVE_REVALIDATION, CACHE_WRITE, QUEUE_SEND, DONE,
    MATCHING_LOCK, INDEX, RECEIVE, SHORTLIST, COMPARE, INDEX_WRITE, CACHE_FLUSH, ACCEPTED_PAIRS,
    PUBLISH, REPLAY_COMPARISONS,
}

internal enum class ArtworkSchedulerLane { PREPARATION, PRODUCER, CONSUMER }
internal enum class ArtworkOperation {
    IDLE, NATIVE_LOOKUP, CACHE_READ, CACHE_WRITE, CACHE_FLUSH, ACQUISITION, MUTEX_WAIT,
    DISPATCH_WAIT, FETCH, DECODE, EXTRACT, INDEX_BUILD, SHORTLIST, MATCH, QUEUE_SEND, PUBLISH,
    STATE_LOCK, CHANNEL_SEND, PRODUCER_JOIN, WORKER_JOIN,
}

/** Only bounded counts, phases and monotonic durations cross the shared-work diagnostic boundary. */
class ArtworkSchedulerSnapshot internal constructor(
    internal val generation: Long,
    internal val stage: ArtworkSchedulerStage,
    internal val preparation: ArtworkSchedulerPhase,
    internal val producer: ArtworkSchedulerPhase,
    internal val consumer: ArtworkSchedulerPhase,
    internal val producerRank: Int,
    internal val consumerRank: Int,
    internal val total: Int,
    internal val enqueued: Int,
    internal val dequeued: Int,
    internal val completed: Int,
    internal val queueSize: Int,
    internal val queueHighWater: Int,
    internal val indexProgress: Int,
    internal val indexTotal: Int,
    internal val elapsedMs: Long,
    internal val preparationElapsedMs: Long,
    internal val producerElapsedMs: Long,
    internal val consumerElapsedMs: Long,
    internal val observationId: Long = 0,
    internal val preparationOperation: ArtworkOperation = ArtworkOperation.IDLE,
    internal val producerOperation: ArtworkOperation = ArtworkOperation.IDLE,
    internal val consumerOperation: ArtworkOperation = ArtworkOperation.IDLE,
    internal val preparationProgress: Int = 0,
    internal val preparationTotal: Int = 0,
    internal val producerProgress: Int = 0,
    internal val producerTotal: Int = 0,
    internal val consumerProgress: Int = 0,
    internal val consumerTotal: Int = 0,
    internal val preparationOperationElapsedMs: Long = 0,
    internal val producerOperationElapsedMs: Long = 0,
    internal val consumerOperationElapsedMs: Long = 0,
    internal val preparationCompletedOperation: ArtworkOperation = ArtworkOperation.IDLE,
    internal val producerCompletedOperation: ArtworkOperation = ArtworkOperation.IDLE,
    internal val consumerCompletedOperation: ArtworkOperation = ArtworkOperation.IDLE,
)

/**
 * Observes the existing producer/consumer; it never selects work or grants native evidence authority.
 * Queue counts are acknowledged transfers minus observed receives, not Channel internals: a handoff
 * can briefly precede the consumer callback. QUEUE_SEND is a phase start, not a verdict of blockage.
 */
internal class ArtworkSchedulerTrace(
    private val generation: Long,
    private val diagnostics: CanonicalLibraryDiagnosticSink,
    private val observationId: Long = 0,
) {
    private val lock = Any()
    private val started = System.nanoTime()
    private var stage = ArtworkSchedulerStage.RUNNING
    private var preparation = ArtworkSchedulerPhase.IDLE
    private var producer = ArtworkSchedulerPhase.IDLE
    private var consumer = ArtworkSchedulerPhase.IDLE
    private var preparationAt = started
    private var producerAt = started
    private var consumerAt = started
    private var producerRank = 0
    private var consumerRank = 0
    private var total = 0
    private var enqueued = 0
    private var dequeued = 0
    private var completed = 0
    private var highWater = 0
    private var indexProgress = 0
    private var indexTotal = 0
    private val operations = ArtworkSchedulerLane.entries.associateWith { OperationState() }

    fun preparing(value: ArtworkSchedulerPhase) = update {
        preparation = value
        preparationAt = System.nanoTime()
    }

    fun scheduled(count: Int) = update { total = count }

    fun producing(value: ArtworkSchedulerPhase, rank: Int) = update {
        producer = value
        producerRank = rank
        producerAt = System.nanoTime()
    }

    fun enqueued(rank: Int) = update {
        // Receiving also confirms transfer: a consumer can resume before send's continuation.
        enqueued = maxOf(enqueued, rank)
        highWater = maxOf(highWater, enqueued - dequeued)
    }

    fun consuming(value: ArtworkSchedulerPhase) = update {
        consumer = value
        consumerAt = System.nanoTime()
    }

    fun received(rank: Int) = update {
        enqueued = maxOf(enqueued, rank)
        dequeued = rank
        consumerRank = rank
        consumer = ArtworkSchedulerPhase.NATIVE_REVALIDATION
        consumerAt = System.nanoTime()
    }

    fun indexed(progress: Int, count: Int) = update {
        indexProgress = progress
        indexTotal = count
    }

    fun completed() = update { completed++ }
    fun end(value: ArtworkSchedulerStage) = update { stage = value }

    fun operation(
        lane: ArtworkSchedulerLane,
        operation: ArtworkOperation,
        progress: Int = 0,
        total: Int = 0,
        elapsedBeforeMs: Long = 0,
    ) = update {
        val current = operations.getValue(lane)
        if (current.operation != operation) {
            current.operation = operation
            current.startedAt = System.nanoTime()
            // A retained acquisition brings measured execution, never an export-time age estimate.
            current.elapsedBeforeMs = elapsedBeforeMs.coerceIn(0L, MAX_DURATION_MS)
            current.completedOperation = ArtworkOperation.IDLE
            current.completedElapsedMs = 0
        }
        current.progress = progress
        current.total = total
    }

    fun operationCompleted(lane: ArtworkSchedulerLane) {
        synchronized(lock) {
            val current = operations.getValue(lane)
            // A nested leaf can already have completed the broad dispatch wrapper's operation.
            if (current.operation == ArtworkOperation.IDLE) return
            update {
                current.completedElapsedMs = current.elapsed(System.nanoTime())
                current.completedOperation = current.operation
                current.operation = ArtworkOperation.IDLE
            }
        }
    }

    private fun update(change: () -> Unit) {
        synchronized(lock) {
            change()
            val now = System.nanoTime()
            fun elapsed(at: Long) = ((now - at) / 1_000_000).coerceAtLeast(0)
            val preparing = operations.getValue(ArtworkSchedulerLane.PREPARATION)
            val producing = operations.getValue(ArtworkSchedulerLane.PRODUCER)
            val consuming = operations.getValue(ArtworkSchedulerLane.CONSUMER)
            val snapshot = ArtworkSchedulerSnapshot(generation, stage, preparation, producer, consumer, producerRank, consumerRank,
                total, enqueued, dequeued, completed, (enqueued - dequeued).coerceAtLeast(0), highWater,
                indexProgress, indexTotal, elapsed(started), elapsed(preparationAt), elapsed(producerAt), elapsed(consumerAt),
                observationId, preparing.operation, producing.operation, consuming.operation,
                preparing.progress, preparing.total, producing.progress, producing.total, consuming.progress, consuming.total,
                preparing.elapsed(now), producing.elapsed(now), consuming.elapsed(now),
                preparing.completedOperation, producing.completedOperation, consuming.completedOperation)
            diagnostics.recordSafely { artworkScheduler(snapshot) }
        }
    }

    private class OperationState {
        var operation = ArtworkOperation.IDLE
        var completedOperation = ArtworkOperation.IDLE
        var startedAt = 0L
        var elapsedBeforeMs = 0L
        var completedElapsedMs = 0L
        var progress = 0
        var total = 0

        fun elapsed(now: Long): Long = if (operation == ArtworkOperation.IDLE) completedElapsedMs
            else elapsedBeforeMs + ((now - startedAt) / 1_000_000L).coerceAtLeast(0L)
    }

    private companion object {
        const val MAX_DURATION_MS = 86_400_000L
    }
}
