package app.gamenative.library.canonical

import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** Collection identity is diagnostic lineage, never an admission or scheduling token. */
internal class ArtworkObservationOwner(val collectorEpoch: Long) : AbstractCoroutineContextElement(Key) {
    val ownerId = next.incrementAndGet()
    companion object Key : CoroutineContext.Key<ArtworkObservationOwner> { private val next = AtomicLong() }
}

/** A retained acquisition reports into its current observer, while preserving its actual operation start. */
internal class ArtworkOperationContext(
    scheduler: ArtworkSchedulerTrace,
    private val lane: ArtworkSchedulerLane = ArtworkSchedulerLane.PRODUCER,
    generation: Long,
) : AbstractCoroutineContextElement(Key) {
    private var scheduler: ArtworkSchedulerTrace? = scheduler
    private var generation = generation
    private var operation = ArtworkOperation.IDLE
    private var started = System.nanoTime()

    @Synchronized fun start(value: ArtworkOperation) {
        operation = value
        started = System.nanoTime()
        scheduler?.operation(lane, value)
    }

    @Synchronized fun completed() {
        scheduler?.operationCompleted(lane)
        operation = ArtworkOperation.IDLE
    }

    @Synchronized fun attach(value: ArtworkSchedulerTrace, currentGeneration: Long) {
        scheduler = value
        generation = currentGeneration
        if (operation != ArtworkOperation.IDLE) value.operation(lane, operation,
            elapsedBeforeMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(0))
    }

    @Synchronized fun detach(retiredGeneration: Long) {
        if (generation == retiredGeneration) scheduler = null
    }

    companion object Key : CoroutineContext.Key<ArtworkOperationContext>
}

internal suspend fun <T> artworkOperation(operation: ArtworkOperation, block: suspend () -> T): T {
    val trace = currentCoroutineContext()[ArtworkOperationContext]
    trace?.start(operation)
    return block().also { trace?.completed() }
}

internal suspend fun <T> artworkDispatch(
    dispatcher: CoroutineDispatcher,
    operation: ArtworkOperation,
    block: suspend () -> T,
): T {
    val trace = currentCoroutineContext()[ArtworkOperationContext]
    trace?.start(ArtworkOperation.DISPATCH_WAIT)
    return withContext(dispatcher) {
        trace?.completed()
        artworkOperation(operation, block)
    }
}

internal suspend fun <T> artworkWork(
    scheduler: ArtworkSchedulerTrace,
    lane: ArtworkSchedulerLane,
    operation: ArtworkOperation,
    progress: Int = 0,
    total: Int = 0,
    dispatcher: CoroutineDispatcher? = null,
    block: suspend () -> T,
): T {
    if (dispatcher != null) scheduler.operation(lane, ArtworkOperation.DISPATCH_WAIT, progress, total)
    suspend fun execute(): T {
        scheduler.operation(lane, operation, progress, total)
        return block().also {
            if (total > 0) scheduler.operation(lane, operation, (progress + 1).coerceAtMost(total), total)
            scheduler.operationCompleted(lane)
        }
    }
    return if (dispatcher == null) execute() else withContext(dispatcher) {
        scheduler.operationCompleted(lane)
        execute()
    }
}

internal fun Throwable.artworkCancellationReason(): ArtworkCausalReason? {
    var current: Throwable? = this
    repeat(8) {
        val value = current ?: return null
        if (value is ArtworkObservationCancelled) return value.reason
        current = value.cause?.takeIf { it !== value }
    }
    return null
}
