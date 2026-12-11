package app.gamenative.library.canonical

import app.gamenative.library.canonical.artwork.ArtworkReference
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException

internal enum class ArtworkCausalStage {
    OBSERVATION_STARTED, OBSERVATION_END_INTENT, OBSERVATION_ENDED, UPSTREAM_COMPLETED,
    REPLACE_INTENT, INPUT_DIFF, WORKER_STARTED, WORKER_CANCEL_REQUESTED, WORKER_JOINED, WORKER_TERMINATED,
    ACQUISITION_STARTED, ACQUISITION_REUSED, ACQUISITION_RETAINED, ACQUISITION_RESUMED,
    ACQUISITION_COMPLETED, ACQUISITION_CANCEL_REQUESTED, ACQUISITION_JOINED,
    COOLDOWN_STARTED, COOLDOWN_SUPPRESSED, COOLDOWN_EXPIRED, COOLDOWN_DISCARDED, FRONTIER_RETAINED,
    CONSUMPTION_STARTED, CONSUMPTION_COMPLETED, CONSUMPTION_PENDING,
    OPERATION_STARTED, OPERATION_COMPLETED, CAPTURE_BASELINE,
}

internal enum class ArtworkCausalReason {
    INITIAL, INPUT_CHANGED, UNCHANGED, UPSTREAM_COMPLETED, UPSTREAM_FAILED, UPSTREAM_CANCELLED,
    SCOPE_CANCELLED, WORKER_CANCELLED, WORKER_FAILED, FINISHED, INVALID_MEMBERSHIP, NO_VISUAL_PEER,
    OWNER_CHANGED, OWNER_RETIRED, OBSERVATION_CLOSED, NATIVE_ADMISSION, REUSED_PENDING,
    SAME_REFERENCE, OTHER_REFERENCE, FEATURES_READY, UNAVAILABLE, TIMED_OUT, IO_FAILED,
    RETRY_COOLDOWN, RETRY_READY, WARM_UNCONSUMED, WARM_COMPLETED, COMPARISON_INCOMPLETE,
    BINDING_STALE, VIEWMODEL_CLEARED, OWNER_STOPPED, ASSEMBLY_SUPERSEDED, GATE_DISABLED,
    PROJECTION_NOT_READY, UNSUPPORTED_CONTEXT, RENDER_FAILED, OWNER_REPLACED,
}

internal enum class ArtworkInputChange {
    INITIAL, UNCHANGED, CARDS, IDENTITY, MEMBERS, COPIES, ELIGIBILITY, AVAILABILITY,
    MANUAL_DECISION, NATIVE_ARTWORK, ARTWORK,
}

internal open class ArtworkObservationCancelled(
    val reason: ArtworkCausalReason,
    val inputRevision: Long? = null,
) : CancellationException(reason.name)

/** A typed diagnostic fact, not an authority to replace, cancel, or schedule work. */
class ArtworkCausalSnapshot internal constructor(
    internal val observationId: Long,
    internal val ownerId: Long?,
    internal val collectorEpoch: Long?,
    internal val stage: ArtworkCausalStage,
    internal val reason: ArtworkCausalReason,
    internal val generation: Long,
    internal val previousGeneration: Long?,
    internal val nextGeneration: Long?,
    internal val changes: Set<ArtworkInputChange>,
    internal val referenceToken: Long?,
    internal val originGeneration: Long?,
    internal val referenceCount: Int?,
    internal val cardCount: Int?,
    internal val copyCount: Int?,
    internal val eligibleCount: Int?,
    internal val elapsedMs: Long?,
    internal val game: ArtworkGameTrace?,
    internal val cardToken: Long?,
    internal val addedCardCount: Int?,
    internal val removedCardCount: Int?,
    internal val addedCopyCount: Int?,
    internal val removedCopyCount: Int?,
    internal val inputRevision: Long?,
    internal val reference: ArtworkReference?,
    internal val waitingReferenceToken: Long?,
    internal val operation: ArtworkOperation?,
)

/** Contains diagnostic lineage only; active identity-free baselines belong to the focused sink. */
internal class ArtworkCausalTrace(
    private val diagnostics: CanonicalLibraryDiagnosticSink,
    private val ownerId: Long? = null,
    private val collectorEpoch: Long? = null,
) {
    val observationId: Long = observations.incrementAndGet()

    fun event(
        stage: ArtworkCausalStage,
        reason: ArtworkCausalReason,
        generation: Long = 0,
        previousGeneration: Long? = null,
        nextGeneration: Long? = null,
        changes: Set<ArtworkInputChange> = emptySet(),
        referenceToken: Long? = null,
        originGeneration: Long? = null,
        referenceCount: Int? = null,
        cardCount: Int? = null,
        copyCount: Int? = null,
        eligibleCount: Int? = null,
        elapsedMs: Long? = null,
        game: ArtworkGameTrace? = null,
        cardToken: Long? = null,
        addedCardCount: Int? = null,
        removedCardCount: Int? = null,
        addedCopyCount: Int? = null,
        removedCopyCount: Int? = null,
        inputRevision: Long? = null,
        reference: ArtworkReference? = null,
        waitingReferenceToken: Long? = null,
        operation: ArtworkOperation? = null,
    ) {
        val snapshot = ArtworkCausalSnapshot(observationId, ownerId, collectorEpoch, stage, reason,
            generation, previousGeneration, nextGeneration, changes.toSet(), referenceToken, originGeneration,
            referenceCount, cardCount, copyCount, eligibleCount, elapsedMs, game, cardToken,
            addedCardCount, removedCardCount, addedCopyCount, removedCopyCount, inputRevision, reference, waitingReferenceToken, operation)
        diagnostics.recordSafely { artworkCausal(snapshot) }
    }

    private companion object {
        val observations = AtomicLong()
    }
}
