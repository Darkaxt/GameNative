package app.gamenative.library.canonical

import app.gamenative.data.GameSource
import app.gamenative.data.canonical.CanonicalGameId
import app.gamenative.data.canonical.EpicStableSourceId
import app.gamenative.data.canonical.MatchDecisionSource
import app.gamenative.data.canonical.OwnedCopyKey
import app.gamenative.library.canonical.ArtworkSchedulerPhase as SchedulerPhase
import app.gamenative.library.canonical.ArtworkSchedulerStage as SchedulerStage
import app.gamenative.library.canonical.artwork.ArtworkFeatureCache
import app.gamenative.library.canonical.artwork.ArtworkFeatureMatcher
import app.gamenative.library.canonical.artwork.ArtworkFeatureSource
import app.gamenative.library.canonical.artwork.ArtworkFeatures
import app.gamenative.library.canonical.artwork.ArtworkMatch
import app.gamenative.library.canonical.artwork.ArtworkReference
import app.gamenative.library.canonical.artwork.ArtworkUrlPolicy
import app.gamenative.library.canonical.artwork.ArtworkVisualIndex
import app.gamenative.library.canonical.artwork.CachedArtworkFeatureSource
import app.gamenative.library.canonical.artwork.ArtworkOriginalInspection
import app.gamenative.library.canonical.artwork.ArtworkAcquisitionStage
import app.gamenative.library.canonical.runtime.OwnedCopyRuntime
import app.gamenative.library.canonical.runtime.OwnedCopyRuntimeRegistry
import app.gamenative.library.canonical.runtime.OwnedCopyRuntimeResult
import app.gamenative.library.canonical.source.SourceOwnedCopyReference
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import java.util.Collections
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield

/** Sole visual-family owner: verified artwork adds presentation relationships, never catalog/copy mutations. */
@Singleton
class CanonicalFamilyArtworkCorroborator internal constructor(
    private val features: ArtworkFeatureSource,
    private val cache: ArtworkFeatureCache,
    private val matcher: ArtworkFeatureMatcher,
    private val lookupRuntime: suspend (OwnedCopyKey) -> OwnedCopyRuntimeResult,
    private val diagnostics: CanonicalLibraryDiagnosticSink = NoOpCanonicalLibraryDiagnosticSink,
    private val inspectOriginal: suspend (ArtworkReference) -> ArtworkOriginalInspection = { ref ->
        ArtworkOriginalInspection(ref, cache.original(ref, freshOnly = false), ArtworkAcquisitionStage.DESCRIPTOR_CACHE_HIT)
    },
) {
    @Inject constructor(features: CachedArtworkFeatureSource, cache: ArtworkFeatureCache,
        matcher: ArtworkFeatureMatcher, runtimes: OwnedCopyRuntimeRegistry, diagnostics: CanonicalLibraryDiagnosticSink) :
        this(features, cache, matcher, runtimes::resolve, diagnostics, features::inspectOriginal)

    private val matching = Mutex()
    private val traceGeneration = AtomicLong()
    private data class Evidence(val edges: Set<Pair<CanonicalGameId, CanonicalGameId>>, val trace: ArtworkTraceSession, val scheduler: ArtworkSchedulerTrace)
    private class WorkerCancellation {
        private var reported = false
        @Synchronized fun report(record: () -> Unit) {
            if (!reported) { reported = true; record() }
        }
    }

    /** Card/stat updates render immediately, but only artwork/membership/override changes replace the worker. */
    internal fun observe(cardsFlow: Flow<List<CanonicalLibraryCard>>): Flow<List<CanonicalLibraryCard>> = channelFlow {
        val owner = currentCoroutineContext()[ArtworkObservationOwner]
        val causal = ArtworkCausalTrace(diagnostics, owner?.ownerId, owner?.collectorEpoch)
        val state = Mutex()
        var latest = emptyList<CanonicalLibraryCard>()
        var generation: List<ArtworkInput>? = null
        var generationId = 0L
        var revision = 0L
        var verified = emptySet<Pair<CanonicalGameId, CanonicalGameId>>()
        var worker: Job? = null
        var workerCancellation = WorkerCancellation()
        val workerFailure = java.util.concurrent.atomic.AtomicReference<ArtworkCausalReason?>()
        val acquisitions = PendingAcquisition(this, causal)
        val cardTokens = mutableMapOf<CanonicalGameId, Long>()
        var nextCardToken = 0L
        var endReason = ArtworkCausalReason.UPSTREAM_FAILED
        causal.event(ArtworkCausalStage.OBSERVATION_STARTED, ArtworkCausalReason.INITIAL)
        suspend fun joinWorker(reason: ArtworkCausalReason) {
            val previous = worker ?: return
            if (!previous.isCompleted) {
                workerCancellation.report {
                    causal.event(ArtworkCausalStage.WORKER_CANCEL_REQUESTED, reason, generationId, inputRevision = revision)
                }
                previous.cancel(ArtworkObservationCancelled(reason))
            }
            previous.join()
            causal.event(ArtworkCausalStage.WORKER_JOINED, reason, generationId, inputRevision = revision)
        }
        try {
            cardsFlow.collect { cards ->
                val input = inputKey(cards)
                val previous = generation
                val changed = state.withLock {
                    latest = cards
                    val changed = input != generation
                    if (changed) { generation = input; verified = emptySet() }
                    send(projectCards(cards, verified))
                    changed
                }
                if (changed) {
                    val next = traceGeneration.incrementAndGet()
                    revision++
                    val oldById = previous.orEmpty().associateBy { it.canonicalId }
                    val newById = input.associateBy { it.canonicalId }
                    val movedCopyKeys = identityMoves(previous.orEmpty(), input)
                    val changes = inputChanges(previous, input) +
                        if (movedCopyKeys.isEmpty()) emptySet() else setOf(ArtworkInputChange.IDENTITY)
                    val oldCopies = previous.orEmpty().flatMap { it.copies }.map { it.key }.toSet()
                    val newCopies = input.flatMap { it.copies }.map { it.key }.toSet()
                    if (previous != null) causal.event(ArtworkCausalStage.REPLACE_INTENT, ArtworkCausalReason.INPUT_CHANGED,
                        next, previousGeneration = generationId, nextGeneration = next, changes = changes,
                        cardCount = input.size, copyCount = newCopies.size, eligibleCount = input.count { it.eligible },
                        inputRevision = revision, addedCardCount = (newById.keys - oldById.keys).size,
                        removedCardCount = (oldById.keys - newById.keys).size,
                        addedCopyCount = (newCopies - oldCopies).size, removedCopyCount = (oldCopies - newCopies).size)
                    val priorCards = acquisitions.diagnosticCards
                    val currentCards = cards.associateBy { it.canonicalId }
                    (oldById.keys + newById.keys).forEach { id ->
                        val before = oldById[id]
                        val after = newById[id]
                        val card = currentCards[id] ?: priorCards[id] ?: return@forEach
                        val game = ArtworkGameTrace.from(card, next, 0, causal.observationId) ?: priorCards[id]?.let { ArtworkGameTrace.from(it, next, 0, causal.observationId) }
                        if (game != null) causal.event(ArtworkCausalStage.INPUT_DIFF,
                            if (before == after) ArtworkCausalReason.UNCHANGED else ArtworkCausalReason.INPUT_CHANGED,
                            next, previousGeneration = generationId, nextGeneration = next,
                            changes = (if (previous == null) setOf(ArtworkInputChange.INITIAL) else cardChanges(before, after)) +
                                if ((before?.copies.orEmpty() + after?.copies.orEmpty()).any { it.key in movedCopyKeys })
                                    setOf(ArtworkInputChange.IDENTITY) else emptySet(), game = game,
                            cardToken = cardTokens.getOrPut(id) { ++nextCardToken }, inputRevision = revision,
                            copyCount = after?.copies?.size ?: 0, eligibleCount = if (after?.eligible == true) 1 else 0)
                    }
                    joinWorker(ArtworkCausalReason.INPUT_CHANGED)
                    acquisitions.retain(input.toSet(), next, generationId, cards)
                    cardTokens.keys.retainAll(newById.keys)
                    generationId = next
                    workerFailure.set(null)
                    workerCancellation = WorkerCancellation()
                    val cancellation = workerCancellation
                    val workerRevision = revision
                    worker = launch {
                        try {
                            relationships(cards, acquisitions, causal, next,
                                if (previous == null) ArtworkCausalReason.INITIAL else ArtworkCausalReason.INPUT_CHANGED,
                                cancellation, workerRevision).collect { evidence ->
                                evidence.scheduler.operation(ArtworkSchedulerLane.CONSUMER, ArtworkOperation.STATE_LOCK)
                                state.withLock {
                                    evidence.scheduler.operationCompleted(ArtworkSchedulerLane.CONSUMER)
                                    if (generation == input) {
                                        verified = evidence.edges
                                        val projected = projectCards(latest, evidence.edges, evidence.trace)
                                        artworkWork(evidence.scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.CHANNEL_SEND) { send(projected) }
                                    }
                                }
                            }
                        } catch (error: Exception) {
                            if (error !is kotlinx.coroutines.CancellationException) workerFailure.set(ArtworkCausalReason.WORKER_FAILED)
                            throw error
                        }
                    }
                }
            }
            causal.event(ArtworkCausalStage.UPSTREAM_COMPLETED, ArtworkCausalReason.UPSTREAM_COMPLETED, generationId, inputRevision = revision)
            worker?.join()
            endReason = ArtworkCausalReason.UPSTREAM_COMPLETED
        } catch (error: kotlinx.coroutines.CancellationException) {
            endReason = error.artworkCancellationReason() ?: acquisitions.failureReason ?: workerFailure.get() ?:
                if (currentCoroutineContext().isActive) ArtworkCausalReason.UPSTREAM_CANCELLED else ArtworkCausalReason.SCOPE_CANCELLED
            throw error
        } catch (error: Exception) {
            endReason = acquisitions.failureReason ?: workerFailure.get() ?: ArtworkCausalReason.UPSTREAM_FAILED
            throw error
        } finally {
            causal.event(ArtworkCausalStage.OBSERVATION_END_INTENT, endReason, generationId, inputRevision = revision)
            withContext(NonCancellable) {
                joinWorker(endReason)
                acquisitions.close(generationId)
                causal.event(ArtworkCausalStage.OBSERVATION_ENDED, endReason, generationId, inputRevision = revision)
            }
        }
    }.distinctUntilChanged()

    private fun identityMoves(before: List<ArtworkInput>, after: List<ArtworkInput>): Set<OwnedCopyKey> {
        val previous = before.flatMap { card -> card.copies.map { it.key to card.canonicalId } }.toMap()
        return after.flatMap { card -> card.copies.filter { previous[it.key]?.let { id -> id != card.canonicalId } == true }
            .map { it.key } }.toSet()
    }

    private fun inputChanges(before: List<ArtworkInput>?, after: List<ArtworkInput>): Set<ArtworkInputChange> {
        if (before == null) return setOf(ArtworkInputChange.INITIAL)
        val old = before.associateBy { it.canonicalId }
        val new = after.associateBy { it.canonicalId }
        return (old.keys + new.keys).flatMap { cardChanges(old[it], new[it]) }.toSet() - ArtworkInputChange.UNCHANGED
    }

    private fun cardChanges(before: ArtworkInput?, after: ArtworkInput?): Set<ArtworkInputChange> {
        if (before == null || after == null) return setOf(ArtworkInputChange.CARDS)
        val changes = linkedSetOf<ArtworkInputChange>()
        if (before.canonicalId != after.canonicalId || before.key != after.key) changes += ArtworkInputChange.IDENTITY
        if (before.members != after.members) changes += ArtworkInputChange.MEMBERS
        if (before.eligible != after.eligible) changes += ArtworkInputChange.ELIGIBILITY
        if (before.cardArtwork != after.cardArtwork) changes += ArtworkInputChange.ARTWORK
        val old = before.copies.associateBy { it.key }
        val new = after.copies.associateBy { it.key }
        if (old.keys != new.keys) changes += ArtworkInputChange.COPIES
        (old.keys intersect new.keys).forEach { key ->
            if (old.getValue(key).availability != new.getValue(key).availability) changes += ArtworkInputChange.AVAILABILITY
            if (old.getValue(key).manualDecision != new.getValue(key).manualDecision) changes += ArtworkInputChange.MANUAL_DECISION
            if (old.getValue(key).artwork != new.getValue(key).artwork) changes += ArtworkInputChange.NATIVE_ARTWORK
        }
        return changes.ifEmpty { setOf(ArtworkInputChange.UNCHANGED) }
    }

    internal fun projectBatches(cards: List<CanonicalLibraryCard>): Flow<List<CanonicalLibraryCard>> =
        relationships(cards).map { projectCards(cards, it.edges, it.trace) }.distinctUntilChanged()

    suspend fun project(cards: List<CanonicalLibraryCard>): List<CanonicalLibraryCard> {
        var projected = cards
        projectBatches(cards).collect { projected = it }
        return projected
    }

    internal suspend fun simulate(cards: List<CanonicalLibraryCard>, selectedKeys: Set<OwnedCopyKey>): AggregationArtworkSimulation =
        AggregationArtworkSimulator.run(cards, selectedKeys, cache, matcher, validate = { summary ->
            val runtime = currentCopy(summary.key, summary, diagnose = false)
            runtime != null && (summary.originalArtwork.isEmpty() || summary.originalArtwork == artworkReferences(runtime))
        }, inspect = inspectOriginal)

    private data class ArtworkInput(
        val canonicalId: CanonicalGameId,
        val key: CanonicalCardKey,
        val eligible: Boolean,
        val members: Set<CanonicalGameId>,
        val copies: List<CopyInput>,
        val cardArtwork: List<ArtworkReference>,
    )
    private data class CopyInput(
        val key: OwnedCopyKey,
        val availability: List<Any?>,
        val manualDecision: List<Any?>,
        val artwork: List<ArtworkReference>,
    )
    private fun inputKey(cards: List<CanonicalLibraryCard>): List<ArtworkInput> = cards.sortedBy { it.canonicalId.value }.map { card ->
        ArtworkInput(card.canonicalId, card.key, CanonicalGameFamilyProjection.eligible(card),
            card.memberSteamAppIds.keys.ifEmpty { setOf(card.canonicalId) },
            card.copies.sortedBy { it.key.toString() }.map { copy ->
                val manual = if (copy.decisionSource == MatchDecisionSource.USER) listOf(copy.matchMethod,
                    copy.confidence, copy.decisionCandidateSteamAppId, copy.decisionResolverVersion, copy.decisionRevision)
                    else emptyList()
                CopyInput(copy.key, listOf(copy.source, copy.unavailableReason, copy.isHidden), manual, copy.originalArtwork)
            }, cardArtworkReferences(card))
    }

    private fun projectCards(cards: List<CanonicalLibraryCard>, evidence: Set<Pair<CanonicalGameId, CanonicalGameId>>,
        trace: ArtworkTraceSession? = null): List<CanonicalLibraryCard> {
        val started = System.nanoTime()
        val projected = CanonicalGameFamilyProjection.project(cards, evidence)
        val relationships = CanonicalGameFamilyProjection.relationships(cards, evidence)
        diagnostics.recordSafely {
            cardsProjected(projected.size, cards.size, cards.sumOf { it.copies.size }, (System.nanoTime() - started) / 1_000_000)
            if (trace != null) for (family in projected) {
                val members = family.memberSteamAppIds.keys.ifEmpty { setOf(family.canonicalId) }
                val reason = relationships.reason(members, family.copies.size)
                for (id in members) {
                    val game = trace.games[id] ?: continue
                    if (trace.publicationChanged(id, members.size, reason)) artworkState(game,
                        ArtworkTraceObservation.of(ArtworkTraceStage.FAMILY_PUBLISHED, familySize = members.size,
                            groupingReason = reason))
                }
            }
        }
        return projected
    }

    private suspend fun compare(left: ArtworkFeatures, right: ArtworkFeatures, scheduler: ArtworkSchedulerTrace): ArtworkMatch {
        val started = System.nanoTime()
        val result = artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.MATCH,
            dispatcher = Dispatchers.Default) { matcher.compare(left, right) }
        currentCoroutineContext().ensureActive()
        diagnostics.recordSafely {
            artworkCompared(ArtworkPairDigest.from(left, right), result, (System.nanoTime() - started) / 1_000_000)
        }
        return result
    }

    private fun unavailable(source: GameSource, reason: ArtworkEvidenceFailure) {
        diagnostics.recordSafely { artworkUnavailable(source, reason) }
    }

    private class PendingOriginal(val reference: ArtworkReference, var owners: Set<ArtworkInput>,
        val work: Deferred<ArtworkFeatures?>, val generation: Long, val operations: ArtworkOperationContext,
        val startedAt: Long = System.nanoTime())
    private data class FailedOriginal(val owners: Set<ArtworkInput>, val atNanos: Long, val generation: Long)

    /** Observation-owned scheduling metadata and one acquisition; neither grants native evidence authority. */
    private inner class PendingAcquisition(private val scope: CoroutineScope, private val causal: ArtworkCausalTrace) {
        private val lock = Mutex()
        @Volatile var failureReason: ArtworkCausalReason? = null
            private set
        private var pending: PendingOriginal? = null
        private var retiring: Pair<PendingOriginal, ArtworkCausalReason>? = null
        private val failures = mutableMapOf<ArtworkReference, FailedOriginal>()
        private val frontier = linkedMapOf<ArtworkReference, Set<ArtworkInput>>()
        private val needsConsumption = hashSetOf<ArtworkReference>()
        private val consumptionOrigins = mutableMapOf<ArtworkReference, Long>()
        private val tokenLock = Any()
        private val tokens = mutableMapOf<ArtworkReference, Long>()
        private var nextToken = 0L
        @Volatile var diagnosticCards = emptyMap<CanonicalGameId, CanonicalLibraryCard>()
            private set
        @Volatile private var generation = 0L

        private fun event(stage: ArtworkCausalStage, reason: ArtworkCausalReason, reference: ArtworkReference,
            owners: Set<ArtworkInput>, origin: Long? = null, previous: Long? = null, elapsed: Long? = null,
            shared: Boolean = false, waiting: ArtworkReference? = null) {
            val token = synchronized(tokenLock) { tokens.getOrPut(reference) { ++nextToken } }
            val waitingToken = synchronized(tokenLock) { waiting?.let { tokens.getOrPut(it) { ++nextToken } } }
            if (shared) causal.event(stage, reason, generation, previousGeneration = previous,
                referenceToken = token, originGeneration = origin, elapsedMs = elapsed, waitingReferenceToken = waitingToken)
            owners.forEach { owner -> diagnosticCards[owner.canonicalId]?.let { card ->
                ArtworkGameTrace.from(card, generation, 0, causal.observationId)?.let { game -> causal.event(stage, reason, generation,
                    previousGeneration = previous, referenceToken = token, originGeneration = origin,
                    elapsedMs = elapsed, game = game, reference = reference, waitingReferenceToken = waitingToken) }
            } }
        }

        suspend fun retain(inputs: Set<ArtworkInput>, next: Long, previous: Long, cards: List<CanonicalLibraryCard>) {
            val eligible = inputs.filterTo(hashSetOf()) { it.eligible }.takeIf { it.size >= 2 }.orEmpty()
            generation = next
            val cancelled = lock.withLock {
                val currentIds = inputs.mapTo(hashSetOf()) { it.canonicalId }
                fun retiredReason(owners: Set<ArtworkInput>) = when {
                    eligible.isEmpty() -> ArtworkCausalReason.NO_VISUAL_PEER
                    owners.none { it.canonicalId in currentIds } -> ArtworkCausalReason.OWNER_RETIRED
                    else -> ArtworkCausalReason.OWNER_CHANGED
                }
                frontier.entries.removeAll { entry ->
                    val retained = entry.value.intersect(eligible)
                    if (retained.isEmpty()) event(ArtworkCausalStage.CONSUMPTION_PENDING, retiredReason(entry.value), entry.key, entry.value,
                        origin = consumptionOrigins[entry.key], previous = previous)
                    entry.setValue(retained)
                    retained.isEmpty()
                }
                needsConsumption.retainAll(frontier.keys)
                consumptionOrigins.keys.retainAll(needsConsumption)
                failures.entries.removeAll { (reference, failure) ->
                    val retired = failure.owners.none { it in eligible }
                    val expired = System.nanoTime() - failure.atNanos >= ORIGINAL_RETRY_NANOS
                    if (retired || expired) event(if (expired && !retired) ArtworkCausalStage.COOLDOWN_EXPIRED else ArtworkCausalStage.COOLDOWN_DISCARDED,
                        if (expired && !retired) ArtworkCausalReason.RETRY_READY else retiredReason(failure.owners),
                        reference, failure.owners, failure.generation, previous)
                    retired || expired
                }
                pending?.let { current ->
                    val retained = current.owners.intersect(eligible)
                    if (retained.isEmpty()) {
                        pending = null
                        val reason = retiredReason(current.owners)
                        event(ArtworkCausalStage.ACQUISITION_CANCEL_REQUESTED, reason, current.reference, current.owners,
                            current.generation, previous, shared = true)
                        (current to reason).also { retiring = it }
                    } else {
                        current.owners = retained
                        event(ArtworkCausalStage.ACQUISITION_RETAINED, ArtworkCausalReason.REUSED_PENDING,
                            current.reference, retained, current.generation, previous, shared = true)
                        null
                    }
                }
            }
            cancelled?.let { (current, reason) ->
                current.work.cancelAndJoin()
                lock.withLock { if (retiring?.first === current) retiring = null }
                event(ArtworkCausalStage.ACQUISITION_JOINED, reason, current.reference, current.owners,
                    current.generation, previous, elapsed = (System.nanoTime() - current.startedAt) / 1_000_000L, shared = true)
            }
            diagnosticCards = cards.associateBy { it.canonicalId }
            lock.withLock {
                synchronized(tokenLock) { tokens.keys.retainAll(frontier.keys + failures.keys + listOfNotNull(pending?.reference)) }
                causal.event(ArtworkCausalStage.FRONTIER_RETAINED,
                    if (previous == 0L) ArtworkCausalReason.INITIAL else ArtworkCausalReason.INPUT_CHANGED, generation,
                    previousGeneration = previous, referenceCount = frontier.size)
            }
        }

        suspend fun failedReferences(): Set<ArtworkReference> = lock.withLock { failures.keys.toSet() }

        suspend fun order(owners: Map<ArtworkReference, Set<ArtworkInput>>, bound: Set<ArtworkReference>): List<ArtworkReference> = lock.withLock {
            // Only currently native-admitted references can retain a waiting position.
            frontier.entries.removeAll { (reference, prior) ->
                val removed = owners[reference].orEmpty().none { it in prior }
                if (removed) event(ArtworkCausalStage.CONSUMPTION_PENDING, ArtworkCausalReason.NATIVE_ADMISSION,
                    reference, prior, consumptionOrigins[reference])
                removed
            }
            needsConsumption.retainAll(frontier.keys)
            consumptionOrigins.keys.retainAll(needsConsumption)
            owners.forEach { (reference, current) -> frontier[reference] = current }
            synchronized(tokenLock) { tokens.keys.retainAll(frontier.keys + failures.keys + listOfNotNull(pending?.reference)) }
            frontier.keys.sortedWith(compareBy({ it in bound && it !in needsConsumption }, { it in failures })).also {
                causal.event(ArtworkCausalStage.FRONTIER_RETAINED, ArtworkCausalReason.NATIVE_ADMISSION, generation, referenceCount = it.size)
                it.filter { ref -> ref in needsConsumption && ref in bound }.forEach { reference ->
                    event(ArtworkCausalStage.CONSUMPTION_PENDING, ArtworkCausalReason.WARM_UNCONSUMED, reference,
                        owners.getValue(reference), consumptionOrigins[reference])
                }
            }
        }

        suspend fun started(reference: ArtworkReference) = lock.withLock {
            // Arm before cache writes: a cancelled channel must not turn unfinished work into warm tail work.
            needsConsumption.add(reference)
            consumptionOrigins.putIfAbsent(reference, generation)
            event(ArtworkCausalStage.CONSUMPTION_STARTED, ArtworkCausalReason.INITIAL, reference,
                frontier[reference].orEmpty(), consumptionOrigins[reference])
        }

        suspend fun enqueued(reference: ArtworkReference) = lock.withLock {
            frontier.remove(reference)?.let { frontier[reference] = it }
        }

        suspend fun consumed(reference: ArtworkReference) = lock.withLock {
            event(ArtworkCausalStage.CONSUMPTION_COMPLETED, ArtworkCausalReason.FINISHED, reference,
                frontier[reference].orEmpty(), consumptionOrigins[reference])
            needsConsumption.remove(reference)
            consumptionOrigins.remove(reference)
        }

        suspend fun incomplete(reference: ArtworkReference, reason: ArtworkCausalReason) = lock.withLock {
            event(ArtworkCausalStage.CONSUMPTION_PENDING, reason, reference,
                frontier[reference].orEmpty(), consumptionOrigins[reference])
        }

        suspend fun detach(retiredGeneration: Long) = lock.withLock { pending?.operations?.detach(retiredGeneration) }

        suspend fun original(reference: ArtworkReference, owners: Set<ArtworkInput>, scheduler: ArtworkSchedulerTrace): ArtworkFeatures? {
            while (true) {
                val current = lock.withLock {
                    failures[reference]?.let { failure ->
                        if (System.nanoTime() - failure.atNanos < ORIGINAL_RETRY_NANOS) {
                            event(ArtworkCausalStage.COOLDOWN_SUPPRESSED, ArtworkCausalReason.RETRY_COOLDOWN,
                                reference, owners, failure.generation)
                            return null
                        }
                        failures.remove(reference)
                        event(ArtworkCausalStage.COOLDOWN_EXPIRED, ArtworkCausalReason.RETRY_READY, reference, owners, failure.generation)
                    }
                    pending?.also {
                        it.operations.attach(scheduler, generation)
                        event(ArtworkCausalStage.ACQUISITION_REUSED,
                            if (it.reference == reference) ArtworkCausalReason.SAME_REFERENCE else ArtworkCausalReason.OTHER_REFERENCE,
                            it.reference, it.owners, it.generation, it.generation,
                            (System.nanoTime() - it.startedAt) / 1_000_000L, shared = true)
                        event(ArtworkCausalStage.ACQUISITION_RESUMED, ArtworkCausalReason.REUSED_PENDING,
                            it.reference, it.owners, it.generation, it.generation)
                        if (it.reference != reference) event(ArtworkCausalStage.ACQUISITION_REUSED, ArtworkCausalReason.OTHER_REFERENCE,
                            reference, owners, it.generation, it.generation,
                            (System.nanoTime() - it.startedAt) / 1_000_000L, waiting = it.reference)
                    } ?: run {
                        val origin = generation
                        val operations = ArtworkOperationContext(scheduler, generation = origin)
                        val startedAt = System.nanoTime()
                        event(ArtworkCausalStage.ACQUISITION_STARTED, ArtworkCausalReason.INITIAL, reference, owners, origin)
                        PendingOriginal(reference, owners, scope.async(operations) {
                            try {
                                this@CanonicalFamilyArtworkCorroborator.original(reference) { reason ->
                                    event(ArtworkCausalStage.ACQUISITION_COMPLETED, reason, reference, owners, origin,
                                        elapsed = (System.nanoTime() - startedAt) / 1_000_000L)
                                }
                            } catch (error: Exception) {
                                if (error !is kotlinx.coroutines.CancellationException) {
                                    failureReason = ArtworkCausalReason.WORKER_FAILED
                                    event(ArtworkCausalStage.ACQUISITION_COMPLETED, ArtworkCausalReason.WORKER_FAILED,
                                        reference, owners, origin, elapsed = (System.nanoTime() - startedAt) / 1_000_000L, shared = true)
                                }
                                throw error
                            }
                        }, origin, operations, startedAt).also { pending = it }
                    }
                }
                val image = current.work.await()
                currentCoroutineContext().ensureActive()
                lock.withLock {
                    if (pending === current) {
                        pending = null
                        if (image == null) {
                            failures[current.reference] = FailedOriginal(current.owners, System.nanoTime(), current.generation)
                            event(ArtworkCausalStage.COOLDOWN_STARTED, ArtworkCausalReason.RETRY_COOLDOWN,
                                current.reference, current.owners, current.generation)
                        }
                    }
                }
                // A different earlier request may have survived cancellation. Its raw cache work is reusable,
                // but its result grants no authority to the current reference or native owners.
                if (current.reference == reference) return image
            }
        }

        suspend fun close(currentGeneration: Long) {
            generation = currentGeneration
            val current = lock.withLock {
                pending.also { value ->
                    if (value != null) event(ArtworkCausalStage.ACQUISITION_CANCEL_REQUESTED, ArtworkCausalReason.OBSERVATION_CLOSED,
                        value.reference, value.owners, value.generation, shared = true)
                    pending = null
                    needsConsumption.forEach { ref -> event(ArtworkCausalStage.CONSUMPTION_PENDING,
                        ArtworkCausalReason.OBSERVATION_CLOSED, ref, frontier[ref].orEmpty(), consumptionOrigins[ref]) }
                    failures.clear(); frontier.clear(); needsConsumption.clear(); consumptionOrigins.clear()
                }
            }
            if (current != null) {
                current.work.cancelAndJoin()
                event(ArtworkCausalStage.ACQUISITION_JOINED, ArtworkCausalReason.OBSERVATION_CLOSED, current.reference,
                    current.owners, current.generation, elapsed = (System.nanoTime() - current.startedAt) / 1_000_000L, shared = true)
            }
            val retired = lock.withLock { retiring.also { retiring = null } }
            if (retired != null) {
                val (work, reason) = retired
                work.work.cancelAndJoin()
                event(ArtworkCausalStage.ACQUISITION_JOINED, reason, work.reference, work.owners, work.generation,
                    elapsed = (System.nanoTime() - work.startedAt) / 1_000_000L, shared = true)
            }
            synchronized(tokenLock) { tokens.clear() }
            diagnosticCards = emptyMap()
        }
    }

    private suspend fun original(reference: ArtworkReference, completed: (ArtworkCausalReason) -> Unit = {}): ArtworkFeatures? {
        var returned = false
        return try {
            val result = withTimeoutOrNull(20_000) { features.original(reference).also { returned = true } }
            completed(if (!returned) ArtworkCausalReason.TIMED_OUT else if (result?.isValid() != true) ArtworkCausalReason.UNAVAILABLE else ArtworkCausalReason.FEATURES_READY)
            result
        } catch (_: IOException) {
            completed(ArtworkCausalReason.IO_FAILED)
            null
        }
    }

    private data class Original(val canonicalId: CanonicalGameId, val summary: OwnedCopySummary,
        val runtime: OwnedCopyRuntime, val reference: ArtworkReference)
    private data class AcquiredOriginal(val reference: ArtworkReference, val image: ArtworkFeatures?, val stale: Boolean, val rank: Int)

    private fun relationships(cards: List<CanonicalLibraryCard>, acquisitions: PendingAcquisition? = null,
        observation: ArtworkCausalTrace? = null, requestedGeneration: Long? = null,
        startReason: ArtworkCausalReason = ArtworkCausalReason.INITIAL,
        cancellationReported: WorkerCancellation? = null, inputRevision: Long? = null): Flow<Evidence> = flow {
        val cancellation = cancellationReported ?: WorkerCancellation()
        val generation = requestedGeneration ?: traceGeneration.incrementAndGet()
        val owner = currentCoroutineContext()[ArtworkObservationOwner]
        val causal = observation ?: ArtworkCausalTrace(diagnostics, owner?.ownerId, owner?.collectorEpoch)
        if (observation == null) causal.event(ArtworkCausalStage.OBSERVATION_STARTED, ArtworkCausalReason.INITIAL)
        val scheduler = ArtworkSchedulerTrace(generation, diagnostics, causal.observationId)
        causal.event(ArtworkCausalStage.WORKER_STARTED, startReason, generation)
        var terminal = ArtworkCausalReason.FINISHED
        val trace = ArtworkTraceSession(cards.mapIndexedNotNull { index, card ->
            ArtworkGameTrace.from(card, generation, index, causal.observationId)?.let { card.canonicalId to it }
        }.toMap())
        fun state(id: CanonicalGameId, observation: ArtworkTraceObservation) {
            trace.games[id]?.let { game -> diagnostics.recordSafely { artworkState(game, observation) } }
        }
        fun stage(id: CanonicalGameId, value: ArtworkTraceStage, reference: ArtworkReference? = null,
            image: ArtworkFeatures? = null, referenceCount: Int? = null, candidateCount: Int? = null) =
            state(id, ArtworkTraceObservation.of(value, reference, image, referenceCount = referenceCount, candidateCount = candidateCount))
        val eligible = cards.filter(CanonicalGameFamilyProjection::eligible).sortedBy { it.canonicalId.value }
        cards.forEach { stage(it.canonicalId, if (CanonicalGameFamilyProjection.eligible(it)) ArtworkTraceStage.QUEUED else ArtworkTraceStage.INELIGIBLE) }
        try {
            if (cards.map { it.canonicalId }.distinct().size != cards.size ||
                cards.flatMap { it.copies }.map { it.key }.let { it.distinct().size != it.size }
            ) {
                cards.forEach { stage(it.canonicalId, ArtworkTraceStage.INVALID_MEMBERSHIP) }
                terminal = ArtworkCausalReason.INVALID_MEMBERSHIP
                withContext(NonCancellable) { acquisitions?.detach(generation) }
                scheduler.end(SchedulerStage.FAILED)
                return@flow
            }
            // No inter-canonical visual edge is possible without a peer; title/metadata projection still runs.
            if (eligible.size < 2) {
                artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.PUBLISH) { emit(Evidence(emptySet(), trace, scheduler)) }
                eligible.forEach { state(it.canonicalId, ArtworkTraceObservation.of(ArtworkTraceStage.FINISHED,
                    comparisonCount = 0, acceptedCount = 0)) }
                withContext(NonCancellable) { acquisitions?.detach(generation) }
                scheduler.end(SchedulerStage.FINISHED)
                return@flow
            }
            scheduler.preparing(SchedulerPhase.NATIVE_VALIDATION)
            val originals = arrayListOf<Original>()
            var nativeProgress = 0
            val nativeTotal = eligible.sumOf { it.copies.size }
            for (card in eligible) {
                stage(card.canonicalId, ArtworkTraceStage.NATIVE_VALIDATING)
                for (summary in card.copies.sortedBy { it.key.toString() }) {
                    val runtime = currentCopy(summary.key, summary, scheduler = scheduler,
                        lane = ArtworkSchedulerLane.PREPARATION, progress = nativeProgress++, total = nativeTotal, causal = causal,
                        generation = generation) { reason ->
                        stage(card.canonicalId, if (reason == ArtworkEvidenceFailure.NATIVE_COPY_UNAVAILABLE)
                            ArtworkTraceStage.NATIVE_UNAVAILABLE else ArtworkTraceStage.STALE_NATIVE_EVIDENCE)
                    } ?: continue
                    val references = artworkReferences(runtime)
                    if (summary.originalArtwork.isNotEmpty() && summary.originalArtwork != references) {
                        unavailable(summary.source, ArtworkEvidenceFailure.STALE_NATIVE_COPY)
                        stage(card.canonicalId, ArtworkTraceStage.STALE_NATIVE_EVIDENCE)
                        continue
                    }
                    (references + cardArtworkReferences(card)).distinct().forEach {
                        originals += Original(card.canonicalId, summary, runtime, it)
                    }
                }
            }
            val byReference = originals.groupBy { it.reference }
            val referencesByCanonical = originals.groupBy({ it.canonicalId }, { it.reference })
            eligible.forEach { card ->
                val refs = originals.filter { it.canonicalId == card.canonicalId }.map { it.reference }.distinct()
                stage(card.canonicalId, if (refs.isEmpty()) ArtworkTraceStage.NO_ADMITTED_ORIGINAL else ArtworkTraceStage.ORIGINALS_ADMITTED,
                    referenceCount = refs.size)
            }
            val comparisons = mutableMapOf<CanonicalGameId, MutableSet<String>>()
            val acceptances = mutableMapOf<CanonicalGameId, MutableSet<String>>()
            val contentByReference = linkedMapOf<ArtworkReference, String>()
            fun contentOwners(): Map<String, Set<CanonicalGameId>> {
                val owners = linkedMapOf<String, MutableSet<CanonicalGameId>>()
                byReference.forEach { (reference, sources) -> contentByReference[reference]?.let { hash ->
                    owners.getOrPut(hash, ::linkedSetOf).addAll(sources.map { it.canonicalId })
                } }
                return owners
            }
            var comparisonOwners = emptyMap<String, Set<CanonicalGameId>>()
            val knownComparisons = mutableMapOf<String, MutableMap<Pair<String, String>, ArtworkTraceMatchResult>>()
            val tracedComparisons = mutableMapOf<CanonicalGameId, MutableSet<String>>()
            fun rememberComparison(left: String, right: String, result: ArtworkTraceMatchResult) {
                val hashes = if (left <= right) left to right else right to left
                knownComparisons.getOrPut(left, ::linkedMapOf)[hashes] = result
                knownComparisons.getOrPut(right, ::linkedMapOf)[hashes] = result
            }
            suspend fun compared(left: String, right: String, accepted: Boolean, cached: Boolean, completed: Boolean = true) {
                currentCoroutineContext().ensureActive()
                val result = if (!completed) ArtworkTraceMatchResult.UNAVAILABLE else if (accepted)
                    ArtworkTraceMatchResult.ACCEPTED else ArtworkTraceMatchResult.REJECTED
                rememberComparison(left, right, result)
                val ids = comparisonOwners[left].orEmpty() + comparisonOwners[right].orEmpty()
                val pair = ArtworkPairDigest.fromHashes(left, right)
                for (id in ids) {
                    currentCoroutineContext().ensureActive()
                    val firstObservation = tracedComparisons.getOrPut(id, ::linkedSetOf).add("${pair.value}:${result.name}")
                    if (cached && !firstObservation) continue
                    if (!cached) comparisons.getOrPut(id, ::linkedSetOf).add(pair.value)
                    if (accepted) acceptances.getOrPut(id, ::linkedSetOf).add(pair.value)
                    state(id, ArtworkTraceObservation.of(if (!completed) ArtworkTraceStage.NATIVE_MATCHER_UNAVAILABLE
                        else if (cached) ArtworkTraceStage.CACHE_HIT else ArtworkTraceStage.COMPARED,
                        pair = pair, matchResult = result,
                        comparisonCount = comparisons[id].orEmpty().size, acceptedCount = acceptances[id].orEmpty().size))
                }
            }
            suspend fun replayComparisons(content: String, acceptedOnly: Boolean = false) {
                for ((index, entry) in knownComparisons[content].orEmpty().toList().withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val (pair, result) = entry
                    if (!acceptedOnly || result == ArtworkTraceMatchResult.ACCEPTED) {
                        compared(pair.first, pair.second, result == ArtworkTraceMatchResult.ACCEPTED, cached = true,
                            completed = result != ArtworkTraceMatchResult.UNAVAILABLE)
                    }
                    if (index % 32 == 31) yield()
                }
            }
            scheduler.preparing(SchedulerPhase.LOAD_BINDINGS)
            artworkWork(scheduler, ArtworkSchedulerLane.PREPARATION, ArtworkOperation.CACHE_READ, dispatcher = Dispatchers.IO) {
                byReference.keys.forEachIndexed { index, ref ->
                    scheduler.operation(ArtworkSchedulerLane.PREPARATION, ArtworkOperation.CACHE_READ, index, byReference.size)
                    cache.contentHash(ref)?.let { contentByReference[ref] = it }
                }
            }
            fun project(accepted: Set<Pair<String, String>>): Set<Pair<CanonicalGameId, CanonicalGameId>> =
                edgesFromContent(referencesByCanonical, contentByReference, accepted)
            suspend fun revalidate(hashes: Set<String>, lane: ArtworkSchedulerLane) {
                for (original in originals) {
                    if (contentByReference[original.reference] !in hashes) continue
                    val refreshed = currentCopy(original.summary.key, original.summary, scheduler = scheduler, lane = lane,
                        causal = causal, generation = generation)
                    if (refreshed == null || !sameEvidence(original.runtime, refreshed)) {
                        contentByReference.remove(original.reference)
                        unavailable(original.summary.source, ArtworkEvidenceFailure.STALE_NATIVE_COPY)
                        stage(original.canonicalId, ArtworkTraceStage.STALE_NATIVE_EVIDENCE, original.reference)
                    }
                }
            }
            scheduler.preparing(SchedulerPhase.LOAD_COMPARISONS)
            val savedComparisons = artworkWork(scheduler, ArtworkSchedulerLane.PREPARATION, ArtworkOperation.CACHE_READ,
                dispatcher = Dispatchers.IO) { cache.comparisonResults() }
            val warm = savedComparisons.filterValues { it }.keys
            scheduler.preparing(SchedulerPhase.WARM_REVALIDATION)
            revalidate(warm.flatMap { listOf(it.first, it.second) }.toSet(), ArtworkSchedulerLane.PREPARATION)
            byReference.forEach { (reference, sources) -> contentByReference[reference]?.let { content ->
                sources.map { it.canonicalId }.distinct().forEach { id ->
                    state(id, ArtworkTraceObservation.of(ArtworkTraceStage.ORIGINAL_CACHE_BOUND,
                        reference = reference, contentHash = content))
                }
            } }
            comparisonOwners = contentOwners()
            // Prime evidence without draining historical rejection diagnostics before missing originals can run.
            scheduler.preparing(SchedulerPhase.PRIME_COMPARISONS)
            for ((pair, accepted) in savedComparisons) {
                currentCoroutineContext().ensureActive()
                rememberComparison(pair.first, pair.second, if (accepted) ArtworkTraceMatchResult.ACCEPTED else ArtworkTraceMatchResult.REJECTED)
            }
            for (pair in warm) compared(pair.first, pair.second, accepted = true, cached = true)
            artworkWork(scheduler, ArtworkSchedulerLane.PREPARATION, ArtworkOperation.PUBLISH) { emit(Evidence(project(warm), trace, scheduler)) }
            val failed = acquisitions?.failedReferences().orEmpty()
            val inputs = inputKey(cards).associateBy { it.canonicalId }
            val referenceOwners = byReference.mapValues { (_, sources) -> sources.map { inputs.getValue(it.canonicalId) }.toSet() }
            val acquisitionOrder = acquisitions?.order(referenceOwners, contentByReference.keys)
                ?: byReference.keys.sortedWith(compareBy({ contentByReference.containsKey(it) }, { it in failed }))
            scheduler.scheduled(acquisitionOrder.size)
            acquisitionOrder.forEachIndexed { index, reference ->
                currentCoroutineContext().ensureActive()
                val sources = byReference.getValue(reference)
                val cacheState = when {
                    contentByReference.containsKey(reference) && reference in failed -> ArtworkScheduleCacheState.WARM_COOLDOWN
                    contentByReference.containsKey(reference) -> ArtworkScheduleCacheState.WARM
                    reference in failed -> ArtworkScheduleCacheState.MISSING_COOLDOWN
                    else -> ArtworkScheduleCacheState.MISSING
                }
                sources.map { it.canonicalId }.distinct().forEach { id ->
                    state(id, ArtworkTraceObservation.of(ArtworkTraceStage.ORIGINAL_SCHEDULED, reference,
                        referenceCount = acquisitionOrder.size, acquisitionRank = index + 1, scheduleCacheState = cacheState))
                }
            }
            scheduler.preparing(SchedulerPhase.LOAD_FEATURE_HASHES)
            val indexedHashes = artworkWork(scheduler, ArtworkSchedulerLane.PREPARATION, ArtworkOperation.CACHE_READ,
                dispatcher = Dispatchers.IO) { cache.featureHashes() }
            scheduler.preparing(SchedulerPhase.DONE)
            coroutineScope {
                // Bound queued descriptors, not just cache-write failures: cache eviction cannot lose queued work.
                val acquired = Channel<AcquiredOriginal>(64)
                val fetching = launch {
                    try {
                        for ((index, reference) in acquisitionOrder.withIndex()) {
                            val sources = byReference.getValue(reference)
                            val rank = index + 1
                            currentCoroutineContext().ensureActive()
                            scheduler.producing(SchedulerPhase.ACQUIRE, rank)
                            sources.map { it.canonicalId }.distinct().forEach { stage(it, ArtworkTraceStage.ORIGINAL_FETCHING, reference) }
                            val owners = referenceOwners.getValue(reference)
                            acquisitions?.started(reference)
                            scheduler.operation(ArtworkSchedulerLane.PRODUCER, ArtworkOperation.ACQUISITION)
                            val image = if (acquisitions == null) withContext(ArtworkOperationContext(scheduler, generation = generation)) {
                                original(reference)
                            } else acquisitions.original(reference, owners, scheduler)
                            scheduler.operationCompleted(ArtworkSchedulerLane.PRODUCER)
                            currentCoroutineContext().ensureActive()
                            scheduler.producing(SchedulerPhase.NATIVE_REVALIDATION, rank)
                            val stale = sources.any { source ->
                                currentCopy(source.summary.key, source.summary, scheduler = scheduler,
                                    lane = ArtworkSchedulerLane.PRODUCER, causal = causal, generation = generation)?.let { sameEvidence(source.runtime, it) } != true
                            }
                            val usable = image?.takeIf { it.isValid() && !stale }
                            if (usable == null) {
                                unavailable(reference.source, if (stale) ArtworkEvidenceFailure.STALE_NATIVE_COPY
                                    else ArtworkEvidenceFailure.ORIGINAL_UNAVAILABLE)
                                sources.map { it.canonicalId }.distinct().forEach { stage(it,
                                    if (stale) ArtworkTraceStage.STALE_NATIVE_EVIDENCE else ArtworkTraceStage.ORIGINAL_UNAVAILABLE, reference) }
                            } else {
                                scheduler.producing(SchedulerPhase.CACHE_WRITE, rank)
                                artworkWork(scheduler, ArtworkSchedulerLane.PRODUCER, ArtworkOperation.CACHE_WRITE, dispatcher = Dispatchers.IO) {
                                    if (cache.contentHash(reference) != usable.contentHash || cache.feature(usable.contentHash) == null)
                                        cache.put(reference, usable)
                                }
                                currentCoroutineContext().ensureActive()
                                sources.map { it.canonicalId }.distinct().forEach { stage(it, ArtworkTraceStage.FEATURES_READY, reference, usable) }
                            }
                            scheduler.producing(SchedulerPhase.QUEUE_SEND, rank)
                            artworkWork(scheduler, ArtworkSchedulerLane.PRODUCER, ArtworkOperation.QUEUE_SEND) {
                                acquired.send(AcquiredOriginal(reference, usable, stale, rank))
                            }
                            scheduler.enqueued(rank)
                            acquisitions?.enqueued(reference)
                        }
                        scheduler.producing(SchedulerPhase.DONE, acquisitionOrder.size)
                    } catch (error: Exception) {
                        acquired.close(error)
                        throw error
                    } finally { acquired.close() }
                }
                try {
                    scheduler.consuming(SchedulerPhase.MATCHING_LOCK)
                    scheduler.operation(ArtworkSchedulerLane.CONSUMER, ArtworkOperation.MUTEX_WAIT)
                    matching.withLock {
                        scheduler.operationCompleted(ArtworkSchedulerLane.CONSUMER)
                        try {
                            scheduler.consuming(SchedulerPhase.INDEX)
                            val index = ArtworkVisualIndex()
                            scheduler.indexed(0, indexedHashes.size)
                            for ((position, hash) in indexedHashes.withIndex()) {
                                currentCoroutineContext().ensureActive()
                                artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.CACHE_READ, position, indexedHashes.size,
                                    Dispatchers.IO) { cache.feature(hash) }?.let { evidence ->
                                    artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.INDEX_BUILD, position, indexedHashes.size,
                                        Dispatchers.Default) { index.add(evidence) }
                                }
                                scheduler.indexed(position + 1, indexedHashes.size)
                            }
                            scheduler.consuming(SchedulerPhase.RECEIVE)
                            for (result in acquired) {
                                scheduler.received(result.rank)
                                currentCoroutineContext().ensureActive()
                                val reference = result.reference
                                val sources = byReference.getValue(reference)
                                val image = result.image
                                // Acquisition and queue residence confer no lasting native authority.
                                val stale = result.stale || sources.any { source ->
                                    currentCopy(source.summary.key, source.summary, scheduler = scheduler,
                                    lane = ArtworkSchedulerLane.CONSUMER, causal = causal, generation = generation)?.let { sameEvidence(source.runtime, it) } != true
                                }
                                if (image == null || stale) {
                                    if (stale && !result.stale) {
                                        unavailable(reference.source, ArtworkEvidenceFailure.STALE_NATIVE_COPY)
                                        sources.map { it.canonicalId }.distinct().forEach { stage(it, ArtworkTraceStage.STALE_NATIVE_EVIDENCE, reference) }
                                    }
                                    contentByReference.remove(reference)
                                    acquisitions?.incomplete(reference, if (stale) ArtworkCausalReason.BINDING_STALE else ArtworkCausalReason.UNAVAILABLE)
                                    scheduler.consuming(SchedulerPhase.ACCEPTED_PAIRS)
                                    val accepted = artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.CACHE_READ, dispatcher = Dispatchers.IO) { cache.acceptedPairs() }
                                    scheduler.consuming(SchedulerPhase.PUBLISH)
                                    artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.PUBLISH) { emit(Evidence(project(accepted), trace, scheduler)) }
                                    scheduler.completed()
                                    scheduler.consuming(SchedulerPhase.RECEIVE)
                                    continue
                                }
                                contentByReference[reference] = image.contentHash
                                comparisonOwners = contentOwners()
                                scheduler.consuming(SchedulerPhase.REPLAY_COMPARISONS)
                                replayComparisons(image.contentHash, acceptedOnly = true)
                                scheduler.consuming(SchedulerPhase.SHORTLIST)
                                val indexed = artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.CACHE_READ, dispatcher = Dispatchers.IO) { cache.isIndexed(image.contentHash) }
                                val pending = if (indexed) emptyList()
                                    else artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.SHORTLIST, dispatcher = Dispatchers.Default) { index.candidates(image) }
                                sources.map { it.canonicalId }.distinct().forEach { stage(it,
                                    if (indexed) ArtworkTraceStage.CACHE_HIT else ArtworkTraceStage.SHORTLISTED,
                                    reference, image, candidateCount = pending.size) }
                                var completed = true
                                for (other in pending) {
                                    currentCoroutineContext().ensureActive()
                                    scheduler.consuming(SchedulerPhase.SHORTLIST)
                                    val cached = artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.CACHE_READ, dispatcher = Dispatchers.IO) { cache.comparison(image.contentHash, other) }
                                    val candidate = artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.CACHE_READ, dispatcher = Dispatchers.IO) { cache.feature(other) }
                                    if (candidate == null) {
                                        completed = false
                                        continue
                                    }
                                    if (cached != null) {
                                        compared(image.contentHash, candidate.contentHash, cached, true)
                                        continue
                                    }
                                    scheduler.consuming(SchedulerPhase.COMPARE)
                                    val match = compare(image, candidate, scheduler)
                                    compared(image.contentHash, candidate.contentHash, match.accepted, false, match.completed)
                                    currentCoroutineContext().ensureActive()
                                    if (match.completed) artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.CACHE_WRITE, dispatcher = Dispatchers.IO) { cache.putComparison(image.contentHash, other, match.accepted) }
                                    else {
                                        completed = false
                                        unavailable(reference.source, ArtworkEvidenceFailure.NATIVE_MATCHER_UNAVAILABLE)
                                    }
                                }
                                val identicalOwners = byReference.filterKeys { contentByReference[it] == image.contentHash }
                                    .values.flatten().map { it.canonicalId }.distinct()
                                if (identicalOwners.size > 1 && artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.CACHE_READ, dispatcher = Dispatchers.IO) { cache.comparison(image.contentHash, image.contentHash) } == null) {
                                    scheduler.consuming(SchedulerPhase.COMPARE)
                                    val match = compare(image, image, scheduler)
                                    compared(image.contentHash, image.contentHash, match.accepted, false, match.completed)
                                    if (match.completed) artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.CACHE_WRITE, dispatcher = Dispatchers.IO) { cache.putComparison(image.contentHash, image.contentHash, match.accepted) }
                                    else {
                                        completed = false
                                        unavailable(reference.source, ArtworkEvidenceFailure.NATIVE_MATCHER_UNAVAILABLE)
                                    }
                                }
                                scheduler.consuming(SchedulerPhase.INDEX_WRITE)
                                artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.INDEX_BUILD, dispatcher = Dispatchers.Default) { index.add(image) }
                                if (completed) artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.CACHE_WRITE, dispatcher = Dispatchers.IO) { cache.markIndexed(image.contentHash) }
                                scheduler.consuming(SchedulerPhase.CACHE_FLUSH)
                                artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.CACHE_FLUSH, dispatcher = Dispatchers.IO) { cache.flush() }
                                scheduler.consuming(SchedulerPhase.ACCEPTED_PAIRS)
                                val accepted = artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.CACHE_READ, dispatcher = Dispatchers.IO) { cache.acceptedPairs() }
                                scheduler.consuming(SchedulerPhase.NATIVE_REVALIDATION)
                                revalidate(accepted.filter { it.first == image.contentHash || it.second == image.contentHash }
                                    .flatMap { listOf(it.first, it.second) }.toSet(), ArtworkSchedulerLane.CONSUMER)
                                scheduler.consuming(SchedulerPhase.PUBLISH)
                                artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.PUBLISH) { emit(Evidence(project(accepted), trace, scheduler)) }
                                if (completed && contentByReference[reference] == image.contentHash) acquisitions?.consumed(reference)
                                else acquisitions?.incomplete(reference, if (completed) ArtworkCausalReason.BINDING_STALE else ArtworkCausalReason.COMPARISON_INCOMPLETE)
                                scheduler.completed()
                                scheduler.consuming(SchedulerPhase.RECEIVE)
                                yield()
                            }
                            scheduler.consuming(SchedulerPhase.DONE)
                        } finally {
                            withContext(NonCancellable) {
                                scheduler.consuming(SchedulerPhase.CACHE_FLUSH)
                                val flushed = artworkWork(scheduler, ArtworkSchedulerLane.CONSUMER, ArtworkOperation.CACHE_FLUSH,
                                    dispatcher = Dispatchers.IO) { cache.flush() }
                                if (!flushed) causal.event(ArtworkCausalStage.OPERATION_COMPLETED, ArtworkCausalReason.UNAVAILABLE, generation,
                                    operation = ArtworkOperation.CACHE_FLUSH)
                            }
                        }
                    }
                } finally {
                    acquired.cancel()
                    scheduler.operation(ArtworkSchedulerLane.CONSUMER, ArtworkOperation.PRODUCER_JOIN)
                    fetching.cancelAndJoin()
                    scheduler.operationCompleted(ArtworkSchedulerLane.CONSUMER)
                }
            }
            // Preserve cached rejection explanations and late owner attribution after acquisition/publication progress.
            scheduler.preparing(SchedulerPhase.REPLAY_COMPARISONS)
            comparisonOwners = contentOwners()
            for (content in comparisonOwners.keys) replayComparisons(content)
            eligible.forEach { state(it.canonicalId, ArtworkTraceObservation.of(ArtworkTraceStage.FINISHED,
                comparisonCount = comparisons[it.canonicalId].orEmpty().size, acceptedCount = acceptances[it.canonicalId].orEmpty().size)) }
            withContext(NonCancellable) { acquisitions?.detach(generation) }
            scheduler.end(SchedulerStage.FINISHED)
        } catch (error: kotlinx.coroutines.CancellationException) {
            val active = currentCoroutineContext().isActive
            terminal = error.artworkCancellationReason() ?: acquisitions?.failureReason ?:
                if (active) ArtworkCausalReason.WORKER_CANCELLED else ArtworkCausalReason.SCOPE_CANCELLED
            // Inherited cancellation can finish before the observation reaches its worker join.
            if (!active) cancellation.report {
                causal.event(ArtworkCausalStage.WORKER_CANCEL_REQUESTED, terminal, generation, inputRevision = inputRevision)
            }
            withContext(NonCancellable) { acquisitions?.detach(generation) }
            scheduler.end(SchedulerStage.CANCELLED)
            eligible.forEach { stage(it.canonicalId, ArtworkTraceStage.CANCELLED) }
            throw error
        } catch (error: Exception) {
            terminal = ArtworkCausalReason.WORKER_FAILED
            withContext(NonCancellable) { acquisitions?.detach(generation) }
            scheduler.end(SchedulerStage.FAILED)
            eligible.forEach { stage(it.canonicalId, ArtworkTraceStage.FAILED) }
            throw error
        } finally {
            withContext(NonCancellable) { acquisitions?.detach(generation) }
            causal.event(ArtworkCausalStage.WORKER_TERMINATED, terminal, generation)
            if (observation == null) causal.event(ArtworkCausalStage.OBSERVATION_ENDED, terminal, generation)
        }
    }.distinctUntilChanged()

    private suspend fun currentCopy(key: OwnedCopyKey, summary: OwnedCopySummary,
        diagnose: Boolean = true, scheduler: ArtworkSchedulerTrace? = null,
        lane: ArtworkSchedulerLane = ArtworkSchedulerLane.PREPARATION, progress: Int = 0, total: Int = 0,
        causal: ArtworkCausalTrace? = null, generation: Long = 0,
        reportFailure: (ArtworkEvidenceFailure) -> Unit = {}): OwnedCopyRuntime? {
        var returned = false
        suspend fun lookup() = withTimeoutOrNull(20_000) { lookupRuntime(key).also { returned = true } }
        val result = if (scheduler == null) lookup() else artworkWork(scheduler, lane, ArtworkOperation.NATIVE_LOOKUP,
            progress, total) { lookup() }
        val copy = (result as? OwnedCopyRuntimeResult.Available)?.copy
        if (!returned && diagnose) causal?.event(ArtworkCausalStage.OPERATION_COMPLETED, ArtworkCausalReason.TIMED_OUT, generation,
            operation = ArtworkOperation.NATIVE_LOOKUP)
        if (copy == null) {
            if (diagnose) unavailable(summary.source, ArtworkEvidenceFailure.NATIVE_COPY_UNAVAILABLE)
            reportFailure(ArtworkEvidenceFailure.NATIVE_COPY_UNAVAILABLE)
            return null
        }
        if (copy.key != key || copy.reference.key != key || summary.source != key.source || copy.isHidden || !exactNativeIdentity(copy)) {
            if (diagnose) unavailable(summary.source, ArtworkEvidenceFailure.STALE_NATIVE_COPY)
            reportFailure(ArtworkEvidenceFailure.STALE_NATIVE_COPY)
            return null
        }
        return copy
    }

    private fun exactNativeIdentity(copy: OwnedCopyRuntime): Boolean {
        val key = copy.key
        val expectedId = when (val reference = copy.reference) {
            is SourceOwnedCopyReference.Steam -> {
                if (key.source != GameSource.STEAM || reference.appId <= 0 || "${reference.appId}" != key.stableSourceId) return false
                "STEAM_${reference.appId}"
            }
            is SourceOwnedCopyReference.Gog -> {
                if (key.source != GameSource.GOG || reference.gameId != key.stableSourceId) return false
                "GOG_${reference.gameId}"
            }
            is SourceOwnedCopyReference.Epic -> {
                if (key.source != GameSource.EPIC || reference.namespace.isBlank() || reference.catalogId.isBlank() ||
                    EpicStableSourceId.encode(reference.namespace, reference.catalogId) != key.stableSourceId) return false
                "EPIC_${reference.localRowId}"
            }
            is SourceOwnedCopyReference.Amazon -> {
                if (key.source != GameSource.AMAZON || reference.productId != key.stableSourceId || reference.entitlementId.isBlank()) return false
                "AMAZON_${reference.localRowId}"
            }
            is SourceOwnedCopyReference.Custom -> return false
        }
        val item = copy.libraryItem ?: return key.source == GameSource.GOG && key.stableSourceId.toIntOrNull() == null
        return item.gameSource == key.source && item.appId == expectedId
    }

    private fun sameEvidence(before: OwnedCopyRuntime, after: OwnedCopyRuntime): Boolean =
        before.key == after.key && before.reference == after.reference &&
            artworkReferences(before) == artworkReferences(after) &&
            before.libraryItem?.appId == after.libraryItem?.appId && before.libraryItem?.gameSource == after.libraryItem?.gameSource

    companion object {
        private const val ORIGINAL_RETRY_NANOS = 60_000_000_000L
        private val STEAM_ASSET_ROOT = Regex("^/(?:steam/apps|store_item_assets/steam/apps)/([1-9][0-9]*)/")

        internal fun edgesFromContent(references: Map<CanonicalGameId, List<ArtworkReference>>,
            contentByReference: Map<ArtworkReference, String>, accepted: Set<Pair<String, String>>): Set<Pair<CanonicalGameId, CanonicalGameId>> {
            val owners = linkedMapOf<String, MutableSet<CanonicalGameId>>()
            references.forEach { (id, refs) -> refs.forEach { reference -> contentByReference[reference]?.let { hash ->
                owners.getOrPut(hash, ::linkedSetOf).add(id)
            } } }
            val edges = linkedSetOf<Pair<CanonicalGameId, CanonicalGameId>>()
            for ((left, right) in accepted) {
                val leftIds = owners[left].orEmpty()
                val rightIds = owners[right].orEmpty()
                if (leftIds.isEmpty() || rightIds.isEmpty()) continue
                val members = (leftIds + rightIds).sortedBy { it.value }
                members.drop(1).forEach { edges += members.first() to it }
            }
            return Collections.unmodifiableSet(edges)
        }

        /** Raw CDN images selected by the existing card generator; the asset ID grants no Steam ownership. */
        internal fun cardArtworkReferences(card: CanonicalLibraryCard): List<ArtworkReference> =
            listOf(card.headerImageUrl, card.heroImageUrl).filter { it.isNotBlank() && it.length <= 2_048 }.mapNotNull { raw ->
                val url = raw.toHttpUrlOrNull() ?: return@mapNotNull null
                val id = STEAM_ASSET_ROOT.find(url.encodedPath)?.groupValues?.get(1)?.toIntOrNull() ?: return@mapNotNull null
                ArtworkUrlPolicy.Default.groupingUrl(GameSource.STEAM, raw, id)?.let {
                    ArtworkReference(GameSource.STEAM, it.toString(), id)
                }
            }.distinct()

        internal fun artworkReferences(copy: OwnedCopyRuntime): List<ArtworkReference> {
            val appId = (copy.reference as? SourceOwnedCopyReference.Steam)?.appId
            val references = listOf(copy.headerImageUrl, copy.heroImageUrl, copy.originalArtworkUrl.orEmpty(), copy.capsuleImageUrl)
                .filter(String::isNotBlank).mapNotNull { raw ->
                    ArtworkUrlPolicy.Default.groupingUrl(copy.key.source, raw, appId)?.let { ArtworkReference(copy.key.source, it.toString(), appId) }
                }.distinct()
            return Collections.unmodifiableList(references)
        }
    }
}
