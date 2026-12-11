package app.gamenative.library.canonical

import android.content.SharedPreferences
import app.gamenative.data.GameSource
import app.gamenative.data.LibraryItem
import app.gamenative.data.canonical.*
import app.gamenative.diagnostics.*
import app.gamenative.library.canonical.artwork.*
import app.gamenative.library.canonical.runtime.OwnedCopyRuntime
import app.gamenative.library.canonical.runtime.OwnedCopyRuntimeResult
import app.gamenative.library.canonical.source.SourceOwnedCopyReference
import app.gamenative.library.metadata.MetadataClock
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ArtworkCausalLoggingTest {
    @get:Rule val temporary = TemporaryFolder()
    private val cards = listOf(card(1), card(2))

    @Test fun replacementConnectsUnrelatedInputChangeToCancellationAndPendingReuse() = runBlocking {
        capture {
            val entered = CompletableDeferred<Unit>()
            val replacement = CompletableDeferred<Unit>()
            val source = MutableStateFlow(cards)
            val sink = sink { if (it.generation >= 2 && it.producer == ArtworkSchedulerPhase.ACQUIRE) replacement.complete(Unit) }
            val worker = launch { owner(sink) {
                if (it.url.endsWith("causal-1.jpg")) null else { entered.complete(Unit); awaitCancellation() }
            }.observe(source).collect() }
            try {
                withTimeout(15_000) { entered.await() }
                source.value = listOf(cards[0].copy(headerImageUrl = steamUrl), cards[1])
                withTimeout(15_000) { replacement.await() }
                val events = events()
                val intent = events.singleOrNull { it.attributes["stage"] == "REPLACE_INTENT" }
                assertNotNull("Replacement must identify the causal boundary, not just CANCELLED", intent)
                val attributes = requireNotNull(intent).attributes
                assertEquals("INPUT_CHANGED", attributes["reason"])
                assertEquals("1", attributes["previous_generation"])
                assertEquals("2", attributes["next_generation"])
                assertEquals("ARTWORK", attributes["change_categories"])
                val observation = attributes["observation_id"]
                assertNotNull(observation)
                assertTrue(events.any { it.attributes["stage"] == "WORKER_JOINED" && it.attributes["correlation_id"] == "1" &&
                    it.attributes["observation_id"] == observation })
                assertTrue("Selected unchanged inputs must be explicit, not inferred from a missing event", events.any {
                    it.attributes["stage"] == "INPUT_DIFF" && it.attributes["public_title"] == "DREDGE" &&
                        it.attributes["change_categories"] == "UNCHANGED" && it.attributes["next_generation"] == "2"
                })
                assertTrue("A surviving acquisition must be attributed to its original and current generations", events.any {
                    it.attributes["stage"] == "ACQUISITION_REUSED" && it.attributes["previous_generation"] == "1" &&
                        it.attributes["correlation_id"] == "2"
                })
                assertFalse(events.toString().contains("Unrelated game"))
                assertFalse(events.toString().contains("2".repeat(64)))
            } finally { worker.cancelAndJoin() }
            assertTrue(events().any { it.attributes["stage"] == "OBSERVATION_ENDED" && it.attributes["reason"] == "SCOPE_CANCELLED" })
        }
    }

    @Test fun selectedOwnerRetirementExplainsPendingDiscardAndCompletedCleanup() = runBlocking {
        capture {
            val entered = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val singleton = CompletableDeferred<Unit>()
            val source = MutableStateFlow(cards)
            val worker = launch {
                owner(sink { if (it.generation >= 2 && it.stage == ArtworkSchedulerStage.FINISHED) singleton.complete(Unit) }) {
                    entered.complete(Unit)
                    try { awaitCancellation() } finally { stopped.complete(Unit) }
                }.observe(source).collect()
            }
            try {
                withTimeout(15_000) { entered.await() }
                source.value = listOf(cards[1])
                withTimeout(15_000) { singleton.await(); stopped.await() }
                val events = events()
                assertTrue("Retiring the last possible visual peer needs a named acquisition cancellation cause", events.any {
                    it.attributes["stage"] == "ACQUISITION_CANCEL_REQUESTED" && it.attributes["reason"] == "NO_VISUAL_PEER"
                })
                assertTrue(events.any { it.attributes["stage"] == "ACQUISITION_JOINED" && it.attributes["reason"] == "NO_VISUAL_PEER" })
                assertTrue(events.any { it.attributes["stage"] == "FRONTIER_RETAINED" && it.attributes["reference_count"] == "0" })
            } finally { worker.cancelAndJoin() }
        }
    }

    @Test fun upstreamFailureIsNotMislabelledAsInputReplacementOrExternalCancellation() = runBlocking {
        capture {
            val entered = CompletableDeferred<Unit>()
            val upstream = flow { emit(cards); entered.await(); throw IOException("private-path-secret") }
            val result = runCatching { owner(sink()) { entered.complete(Unit); awaitCancellation() }.observe(upstream).collect() }
            assertTrue(result.exceptionOrNull() is IOException)
            val events = events()
            assertTrue("The owning observation must retain the upstream failure before child cleanup", events.any {
                it.attributes["stage"] == "OBSERVATION_END_INTENT" && it.attributes["reason"] == "UPSTREAM_FAILED"
            })
            assertTrue(events.any { it.attributes["stage"] == "OBSERVATION_ENDED" && it.attributes["reason"] == "UPSTREAM_FAILED" })
            assertFalse(events.any { it.attributes["stage"] == "REPLACE_INTENT" })
            assertFalse(events.toString().contains("private-path-secret"))
        }
    }

    @Test fun finiteUpstreamCompletionHasItsOwnTerminalEvidence() = runBlocking {
        capture {
            owner(sink()) { null }.observe(flowOf(cards.take(1))).collect()
            assertTrue(events().any { it.attributes["stage"] == "UPSTREAM_COMPLETED" })
            assertTrue(events().any { it.attributes["stage"] == "OBSERVATION_ENDED" && it.attributes["reason"] == "UPSTREAM_COMPLETED" })
        }
    }

    @Test fun captureEnabledMidFlightExportsBaselinesForEveryConcurrentObservation() = runBlocking {
        capture(enabled = false) {
            val entered = List(2) { CompletableDeferred<Unit>() }
            val workers = entered.map { fence -> launch {
                owner(sink()) { fence.complete(Unit); awaitCancellation() }.observe(MutableStateFlow(cards)).collect()
            } }
            try {
                withTimeout(15_000) { entered.forEach { it.await() } }
                assertTrue(FeatureDiagnostics.startFocusedCapture("DREDGE"))
                val baselines = events().filter { it.attributes["stage"] == "CAPTURE_BASELINE" }
                assertEquals("Each active observation needs its own truthful mid-flight baseline", 2,
                    baselines.map { it.attributes["observation_id"] }.distinct().size)
                assertTrue(baselines.all { it.attributes["snapshot_age_ms"]?.toLongOrNull() != null })
                assertFalse(events().any { it.attributes["stage"] == "OBSERVATION_STARTED" })
            } finally { workers.forEach { it.cancelAndJoin() } }
        }
    }

    @Test fun blockedNativeValidationExposesCurrentOperationAndProgressBeforeCancellation() = runBlocking {
        capture {
            val entered = CompletableDeferred<Unit>()
            val worker = launch { owner(sink(), lookup = { entered.complete(Unit); awaitCancellation() }) { null }
                .observe(MutableStateFlow(cards)).collect() }
            try {
                withTimeout(15_000) { entered.await() }
                val snapshot = events().last { it.attributes["operation"] == "ARTWORK_SCHEDULER" }.attributes
                assertEquals("NATIVE_LOOKUP", snapshot["preparation_operation"])
                assertEquals("0", snapshot["preparation_progress"])
                assertEquals("2", snapshot["preparation_total"])
                assertNotNull(snapshot["observation_id"])
            } finally { worker.cancelAndJoin() }
            val chain = events()
            val cancellations = chain.filter { it.attributes["stage"] == "WORKER_CANCEL_REQUESTED" &&
                it.attributes["reason"] == "SCOPE_CANCELLED" }
            assertEquals("Inherited cancellation must be recorded exactly once", 1, cancellations.size)
            val terminal = chain.indexOfFirst { it.attributes["stage"] == "WORKER_TERMINATED" }
            assertTrue("Inherited cancellation must precede its terminal",
                terminal > chain.indexOf(cancellations.single()))
            assertTrue(chain.any { it.attributes["stage"] == "WORKER_JOINED" })
        }
    }

    @Test fun everyReplacementInputCategoryHasTargetAttributionWithoutPrivateObjectDumps() = runBlocking {
        val target = cards[1]
        val changed = listOf(
            "CARDS" to emptyList(),
            "IDENTITY" to listOf(target.copy(key = CanonicalCardKey.Independent(target.copies.single().key))),
            "MEMBERS" to listOf(target.copy(memberSteamAppIds = mapOf(target.canonicalId to null, cards[0].canonicalId to null))),
            "COPIES" to listOf(target.copy(copies = emptyList())),
            "ELIGIBILITY" to listOf(target.copy(familyGroupingSuppressed = true)),
            "AVAILABILITY" to listOf(target.copy(copies = target.copies.map { it.copy(isHidden = true) })),
            "MANUAL_DECISION" to listOf(target.copy(copies = target.copies.map { it.copy(decisionSource = MatchDecisionSource.USER) })),
            "NATIVE_ARTWORK" to listOf(target.copy(copies = target.copies.map { it.copy(originalArtwork = listOf(
                ArtworkReference(GameSource.GOG, "https://images.gog.com/changed.jpg"))) })),
            "ARTWORK" to listOf(target.copy(headerImageUrl = steamUrl)),
        )
        for ((category, replacement) in changed) capture {
            val terminals = kotlinx.coroutines.channels.Channel<Long>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val upstream = MutableStateFlow(cards)
            val worker = launch { owner(sink { if (it.stage == ArtworkSchedulerStage.FINISHED) terminals.trySend(it.generation) }) { null }
                .observe(upstream).collect() }
            try {
                withTimeout(15_000) { while (terminals.receive() != 1L) Unit }
                upstream.value = listOf(cards[0]) + replacement
                withTimeout(15_000) { while (terminals.receive() != 2L) Unit }
                val intentEvent = events().singleOrNull { it.attributes["stage"] == "REPLACE_INTENT" }
                assertNotNull("Replacement must export an actionable cause for $category", intentEvent)
                val intent = requireNotNull(intentEvent).attributes
                assertTrue("Missing shared $category cause: $intent", category in intent["change_categories"].orEmpty().split(','))
                val selected = events().single { it.attributes["stage"] == "INPUT_DIFF" &&
                    it.attributes["public_title"] == "DREDGE" && it.attributes["next_generation"] == "2" }.attributes
                assertTrue("Missing selected $category attribution: $selected", category in selected["change_categories"].orEmpty().split(','))
                assertNotNull(selected["card_token"])
                assertEquals(intent["observation_id"], selected["observation_id"])
                assertFalse(events().toString().contains(target.canonicalId.value))
            } finally { worker.cancelAndJoin(); terminals.cancel() }
        }
    }

    @Test fun harmlessRenderingAndAutomaticDecisionEmissionsDoNotInventReplacement() = runBlocking {
        capture {
            val entered = CompletableDeferred<Unit>()
            val rendered = CompletableDeferred<Unit>()
            val upstream = MutableStateFlow(cards)
            val worker = launch { owner(sink()) { entered.complete(Unit); awaitCancellation() }.observe(upstream).collect {
                if (it.any { card -> card.displayName == "Changed display only" }) rendered.complete(Unit)
            } }
            try {
                withTimeout(15_000) { entered.await() }
                upstream.value = cards.map { it.copy(displayName = "Changed display only", copies = it.copies.map { copy ->
                    copy.copy(playtimeMinutes = 200, isInstalled = true, decisionRevision = 800,
                        confidence = MatchConfidence.REVIEW_REQUIRED)
                }) }
                withTimeout(15_000) { rendered.await() }
                assertTrue("Observation start must be recorded", events().any { it.attributes["stage"] == "OBSERVATION_STARTED" })
                assertFalse(events().any { it.attributes["stage"] == "REPLACE_INTENT" })
                assertEquals(setOf("1"), events().filter { it.attributes["stage"] == "WORKER_STARTED" }
                    .map { it.attributes["correlation_id"] }.toSet())
            } finally { worker.cancelAndJoin() }
        }
    }

    @Test fun upstreamCancellationWhileScopeRemainsActiveIsNotExternalShutdown() = runBlocking {
        capture {
            val result = runCatching { owner(sink()) { null }.observe(flow {
                emit(cards.take(1)); throw CancellationException("do-not-export-upstream-message")
            }).collect() }
            assertTrue(result.exceptionOrNull() is CancellationException)
            assertTrue(events().any { it.attributes["stage"] == "OBSERVATION_ENDED" && it.attributes["reason"] == "UPSTREAM_CANCELLED" })
            assertFalse(events().toString().contains("do-not-export-upstream-message"))
        }
    }

    @Test fun independentlyCancelledWorkerHasTerminalCauseWithoutFabricatingObservationShutdown() = runBlocking {
        capture {
            val stopped = CompletableDeferred<Unit>()
            val worker = launch { owner(sink { if (it.stage == ArtworkSchedulerStage.CANCELLED) stopped.complete(Unit) }) {
                throw CancellationException("do-not-export-worker-message")
            }.observe(MutableStateFlow(cards)).collect() }
            try {
                withTimeout(15_000) { stopped.await() }
                yield()
                assertTrue(worker.isActive)
                assertTrue(events().any { it.attributes["stage"] == "WORKER_TERMINATED" && it.attributes["reason"] == "WORKER_CANCELLED" })
                assertFalse(events().any { it.attributes["stage"] == "OBSERVATION_ENDED" })
            } finally { worker.cancelAndJoin() }
        }
    }

    @Test fun cancellationIntentIsExportableWhileNonCancellableAcquisitionCleanupIsStillWaiting() = runBlocking {
        capture {
            val entered = CompletableDeferred<Unit>()
            val cleanup = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val worker = launch { owner(sink()) {
                entered.complete(Unit)
                try { awaitCancellation() } finally { withContext(NonCancellable) { cleanup.complete(Unit); release.await() } }
            }.observe(MutableStateFlow(cards)).collect() }
            try {
                withTimeout(15_000) { entered.await() }
                worker.cancel()
                withTimeout(15_000) { cleanup.await() }
                yield()
                assertFalse(worker.isCompleted)
                val before = events()
                assertTrue("Cancellation intent cannot be delayed until blocked cleanup ends", before.any {
                    it.attributes["stage"] == "OBSERVATION_END_INTENT" && it.attributes["reason"] == "SCOPE_CANCELLED"
                })
                assertFalse(before.any { it.attributes["stage"] == "OBSERVATION_ENDED" })
            } finally { release.complete(Unit); worker.cancelAndJoin() }
            assertTrue(events().any { it.attributes["stage"] == "ACQUISITION_JOINED" })
            assertTrue(events().any { it.attributes["stage"] == "OBSERVATION_ENDED" })
        }
    }

    @Test fun recreatedColdObservationDoesNotReuseItsPredecessorsLifecycleIdentity() = runBlocking {
        capture {
            val producer = owner(sink()) { null }
            repeat(2) { producer.observe(flowOf(cards.take(1))).collect() }
            val starts = events().filter { it.attributes["stage"] == "OBSERVATION_STARTED" }
            val ends = events().filter { it.attributes["stage"] == "OBSERVATION_ENDED" }
            assertEquals(2, starts.size)
            assertEquals(2, starts.map { it.attributes["observation_id"] }.toSet().size)
            assertEquals(starts.map { it.attributes["observation_id"] }.toSet(), ends.map { it.attributes["observation_id"] }.toSet())
        }
    }

    @Test fun warmUnconsumedTargetRecoveryLinksDifferentPendingReferenceAndActualCompletedConsumption() = runBlocking {
        withTimeout(30_000) { capture {
            var current = cards + card(3)
            var admitHeldOriginal = true
            val upstream = MutableStateFlow(current)
            val cache = ArtworkFeatureCache(temporary.newFolder(), MetadataClock { 100L })
            fun feature(ref: ArtworkReference) = ArtworkFeatures(ArtworkFeatures.hash(ref.url.toByteArray()),
                64, 64, FloatArray(48) { 0.5f }, ByteArray(24 * 32))
            val historical = ArtworkReference(GameSource.GOG, "https://images.gog.com/historical.jpg")
            cache.put(historical, feature(historical))
            val enteredComparison = java.util.concurrent.CountDownLatch(1)
            val releaseComparison = java.util.concurrent.CountDownLatch(1)
            var firstMatch = true
            val matcher = mockk<ArtworkFeatureMatcher>()
            every { matcher.compare(any(), any()) } answers {
                if (firstMatch) {
                    firstMatch = false
                    enteredComparison.countDown()
                    assertTrue(releaseComparison.await(15, java.util.concurrent.TimeUnit.SECONDS))
                }
                ArtworkMatch(false, 30, 0, 0.0, 0.0, 0, 1.0)
            }
            val held = CompletableDeferred<Unit>()
            val releaseHeld = CompletableDeferred<Unit>()
            val replaced = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val resumed = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<Unit>()
            val facade = sink {
                if (it.generation == 1L && it.stage == ArtworkSchedulerStage.CANCELLED) cancelled.complete(Unit)
                if (it.generation == 2L && it.producer == ArtworkSchedulerPhase.ACQUIRE) resumed.complete(Unit)
                if (it.generation == 2L && it.stage == ArtworkSchedulerStage.FINISHED) finished.complete(Unit)
            }
            val producer = CanonicalFamilyArtworkCorroborator(object : ArtworkFeatureSource {
                override suspend fun original(reference: ArtworkReference): ArtworkFeatures? {
                    if (reference.url.endsWith("causal-3.jpg")) { held.complete(Unit); releaseHeld.await(); return null }
                    return feature(reference)
                }
            }, cache, matcher, { key ->
                val native = runtime(current.single { it.copies.single().key == key })
                OwnedCopyRuntimeResult.Available(if (key.stableSourceId == "3" && !admitHeldOriginal)
                    native.copy(originalArtworkUrl = null) else native)
            }, facade)
            val worker = launch { producer.observe(upstream).collect {
                if (it.any { value -> value.headerImageUrl == steamUrl }) replaced.complete(Unit)
            } }
            val target = ArtworkReference(GameSource.GOG, "https://images.gog.com/causal-2.jpg")
            try {
                held.await()
                assertTrue(withContext(Dispatchers.Default) { enteredComparison.await(15, java.util.concurrent.TimeUnit.SECONDS) })
                assertNotNull(cache.contentHash(target))
                assertFalse(cache.isIndexed(feature(target).contentHash))
                // Keep raw work alive, but remove its stale reference from the new native frontier.
                // Otherwise reference3 schedules first and never exercises a different-reference wait.
                admitHeldOriginal = false
                current = listOf(current[0].copy(headerImageUrl = steamUrl), current[1], current[2])
                upstream.value = current
                replaced.await()
                yield()
                releaseComparison.countDown()
                cancelled.await()
                // The next worker must first await a different retained original, not silently reacquire it.
                resumed.await()
                yield()
                val waiting = events().firstOrNull { it.attributes["stage"] == "ACQUISITION_REUSED" &&
                    it.attributes["public_title"] == "DREDGE" && it.attributes["reason"] == "OTHER_REFERENCE" }
                assertNotNull("Expose the earlier retained reference that holds the selected target", waiting)
                assertNotEquals(waiting!!.attributes["reference_token"], waiting.attributes["waiting_reference_token"])
                releaseHeld.complete(Unit)
                finished.await()
                val recovered = events().filter { it.attributes["public_title"] == "DREDGE" }
                assertTrue(recovered.any { it.attributes["stage"] == "CONSUMPTION_PENDING" &&
                    it.attributes["reason"] == "WARM_UNCONSUMED" && it.attributes["correlation_id"] == "2" &&
                    it.attributes["origin_generation"] == "1" })
                assertTrue(recovered.any { it.attributes["stage"] == "CONSUMPTION_COMPLETED" &&
                    it.attributes["correlation_id"] == "2" && it.attributes["origin_generation"] == "1" })
                assertTrue(cache.isIndexed(feature(target).contentHash))
                assertEquals(false, cache.comparison(feature(target).contentHash, feature(historical).contentHash))
            } finally { releaseComparison.countDown(); releaseHeld.complete(Unit); worker.cancelAndJoin() }
        } }
    }

    @Test fun unchangedFailedTargetExplainsCooldownRatherThanInventingASecondDownload() = runBlocking {
        capture {
            val upstream = MutableStateFlow(cards)
            val terminal = kotlinx.coroutines.channels.Channel<Long>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val acquired = mutableListOf<ArtworkReference>()
            val worker = launch { owner(sink { if (it.stage == ArtworkSchedulerStage.FINISHED) terminal.trySend(it.generation) }) {
                acquired += it
                null
            }.observe(upstream).collect() }
            try {
                withTimeout(15_000) { while (terminal.receive() != 1L) Unit }
                upstream.value = listOf(cards[0].copy(headerImageUrl = steamUrl), cards[1])
                withTimeout(15_000) { while (terminal.receive() != 2L) Unit }
                assertEquals(1, acquired.count { it.url.endsWith("causal-2.jpg") })
                val target = events().filter { it.attributes["public_title"] == "DREDGE" }
                assertTrue(target.any { it.attributes["stage"] == "COOLDOWN_STARTED" && it.attributes["origin_generation"] == "1" })
                assertTrue(target.any { it.attributes["stage"] == "COOLDOWN_SUPPRESSED" &&
                    it.attributes["correlation_id"] == "2" && it.attributes["origin_generation"] == "1" })
                assertFalse(target.any { it.attributes["stage"] == "CONSUMPTION_COMPLETED" })
            } finally { worker.cancelAndJoin(); terminal.cancel() }
        }
    }

    @Test fun failedAcquisitionChildIsNotMislabelledAsAnUpstreamFailureOrExternalShutdown() = runBlocking {
        capture {
            val result = runCatching { owner(sink()) { throw IllegalStateException("private-source-failure") }
                .observe(MutableStateFlow(cards)).collect() }
            assertTrue(result.exceptionOrNull() is IllegalStateException)
            assertTrue(events().any { it.attributes["stage"] == "OBSERVATION_ENDED" && it.attributes["reason"] == "WORKER_FAILED" })
            assertTrue(events().any { it.attributes["stage"] == "ACQUISITION_COMPLETED" && it.attributes["reason"] == "WORKER_FAILED" })
            assertFalse(events().toString().contains("private-source-failure"))
        }
    }

    @Test fun clearingEnabledHistoryKeepsTruthfulBaselinesForStillActiveObservations() = runBlocking {
        capture {
            val entered = List(2) { CompletableDeferred<Unit>() }
            val workers = entered.map { fence -> launch {
                owner(sink()) { fence.complete(Unit); awaitCancellation() }.observe(MutableStateFlow(cards)).collect()
            } }
            try {
                withTimeout(15_000) { entered.forEach { it.await() } }
                FeatureDiagnostics.clear()
                val baselines = events().filter { it.attributes["stage"] == "CAPTURE_BASELINE" }
                assertEquals(2, baselines.map { it.attributes["observation_id"] }.distinct().size)
                assertFalse(events().any { it.attributes["stage"] == "OBSERVATION_STARTED" })
            } finally { workers.forEach { it.cancelAndJoin() } }
        }
    }

    @Test fun nativeLookupTimeoutIdentifiesTheActualOperationWithoutInventingAnAcquisition() = runTest {
        capture {
            owner(sink(), lookup = { awaitCancellation() }) { error("No native original was admitted") }
                .observe(flowOf(cards)).collect()
            val timeouts = events().filter { it.attributes["stage"] == "OPERATION_COMPLETED" &&
                it.attributes["reason"] == "TIMED_OUT" }
            assertEquals(2, timeouts.size)
            assertTrue(timeouts.all { it.attributes["work_operation"] == "NATIVE_LOOKUP" })
            assertFalse(events().any { it.attributes["stage"] == "ACQUISITION_STARTED" })
            assertTrue(events().any { it.attributes["stage"] == "OBSERVATION_ENDED" &&
                it.attributes["reason"] == "UPSTREAM_COMPLETED" })
        }
    }

    @Test fun originalTimeoutIsAnAcquisitionOutcomeRatherThanAnUpstreamFailure() = runTest {
        capture {
            owner(sink()) { awaitCancellation() }.observe(flowOf(cards)).collect()
            val target = events().filter { it.attributes["public_title"] == "DREDGE" }
            assertTrue(target.any { it.attributes["stage"] == "ACQUISITION_COMPLETED" &&
                it.attributes["reason"] == "TIMED_OUT" })
            assertTrue(target.any { it.attributes["stage"] == "COOLDOWN_STARTED" })
            assertFalse(target.any { it.attributes["stage"] == "CONSUMPTION_COMPLETED" })
            assertTrue(events().any { it.attributes["stage"] == "OBSERVATION_ENDED" &&
                it.attributes["reason"] == "UPSTREAM_COMPLETED" })
        }
    }

    private fun sink(callback: (ArtworkSchedulerSnapshot) -> Unit = {}): CanonicalLibraryDiagnosticSink {
        val facade = FeatureCanonicalLibraryDiagnostics()
        return object : CanonicalLibraryDiagnosticSink by facade {
            override fun artworkScheduler(snapshot: ArtworkSchedulerSnapshot) { facade.artworkScheduler(snapshot); callback(snapshot) }
        }
    }
    private fun events() = FeatureDiagnostics.focusedCaptureReport().events

    private fun owner(sink: CanonicalLibraryDiagnosticSink,
        lookup: suspend (OwnedCopyKey) -> OwnedCopyRuntimeResult = { key ->
            OwnedCopyRuntimeResult.Available(runtime(cards.single { it.copies.single().key == key }))
        }, acquire: suspend (ArtworkReference) -> ArtworkFeatures?) = CanonicalFamilyArtworkCorroborator(
        object : ArtworkFeatureSource { override suspend fun original(reference: ArtworkReference) = acquire(reference) },
        ArtworkFeatureCache(temporary.newFolder(), MetadataClock { 100L }), mockk(), lookup, sink)

    private suspend fun capture(enabled: Boolean = true, block: suspend () -> Unit) {
        val store = FeatureDiagnostics::class.java.getDeclaredField("store").apply { isAccessible = true }
        val focused = FeatureDiagnostics::class.java.getDeclaredField("focusedCapture").apply { isAccessible = true }
        val previousStore = store.get(null)
        val previousFocused = focused.get(null)
        val preferences = mockk<SharedPreferences>(relaxed = true)
        every { preferences.getString("title", "") } returns "DREDGE"
        every { preferences.getBoolean("enabled", false) } returns enabled
        every { preferences.getBoolean("full", false) } returns false
        every { preferences.edit().putString(any(), any()).putBoolean(any(), any()).putBoolean(any(), any()).commit() } returns true
        try {
            store.set(null, DiagnosticLogStore(temporary.newFolder()))
            focused.set(null, FocusedDiagnosticCapture(temporary.newFolder(), preferences))
            block()
            val sharedOperations = setOf("ARTWORK_CAUSAL", "ARTWORK_SCHEDULER")
            assertFalse(FeatureDiagnostics.recent(10_000).any { it.attributes["operation"] in sharedOperations })
            assertFalse(FeatureDiagnostics.currentGameStates().any { it.attributes["operation"] in sharedOperations })
        } finally {
            FeatureDiagnostics.clear()
            focused.set(null, previousFocused)
            store.set(null, previousStore)
        }
    }

    private fun runtime(card: CanonicalLibraryCard): OwnedCopyRuntime {
        val copy = card.copies.single()
        return OwnedCopyRuntime(copy.key, SourceOwnedCopyReference.Gog(copy.key, copy.key.stableSourceId),
            LibraryItem(appId = "GOG_${copy.key.stableSourceId}", name = copy.nativeTitle, gameSource = GameSource.GOG),
            copy.nativeTitle, emptySet(), "", null, CanonicalAppType.GAME, emptySet(), emptySet(), emptySet(),
            "", "", "", "", 1f, null, null, null, false, false, false, false, false, null, null,
            setOf(OwnedCopyOperation.INSTALL), originalArtworkUrl = "https://images.gog.com/causal-${copy.key.stableSourceId}.jpg")
    }
    private fun card(index: Long): CanonicalLibraryCard {
        val id = CanonicalGameId.parse(UUID(0, index).toString())
        val key = OwnedCopyKey(AccountScope("2".repeat(64)), GameSource.GOG, "$index")
        val copy = OwnedCopySummary(key, GameSource.GOG, if (index == 2L) "DREDGE" else "Unrelated game", null, null, null,
            false, false, false, false, false, null, null, setOf(OwnedCopyOperation.INSTALL), null, true,
            MatchMethod.UNMATCHED, MatchConfidence.UNMATCHED, MatchDecisionSource.AUTOMATIC, null, CURRENT_RESOLVER_VERSION, 100)
        return CanonicalLibraryCard(CanonicalCardKey.Grouped(id), id, "Public title $index", CanonicalAppType.GAME,
            "", "", "", "", 1f, emptySet(), setOf(GameSource.GOG), listOf(copy), null, emptySet(), false)
    }
    private val steamUrl = "https://shared.akamai.steamstatic.com/store_item_assets/steam/apps/1562430/header.jpg"
}
