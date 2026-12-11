package app.gamenative.diagnostics

import android.content.Context
import app.gamenative.BuildConfig
import java.io.File
import java.util.UUID
import kotlinx.serialization.json.Json
import timber.log.Timber

object FeatureDiagnostics {
    private val sessionId: String = UUID.randomUUID().toString()

    @Volatile
    private var store: DiagnosticLogStore? = null
    @Volatile
    private var focusedCapture: FocusedDiagnosticCapture? = null
    private val gameStates = linkedMapOf<String, DiagnosticEvent>()
    private const val MAX_GAME_STATES = 8_192
    private const val MAX_ARTWORK_OBSERVATIONS = 512
    private val artworkBaselineLock = Any()
    private class ArtworkBaseline(val event: DiagnosticEvent, val observedAtMs: Long)
    private val artworkObservations = linkedMapOf<Long, ArtworkBaseline>()
    private val artworkSchedulers = linkedMapOf<Long, ArtworkBaseline>()
    private var artworkBaselineLosses = 0
    private var activeArtworkObservationCount = 0L

    @Synchronized
    fun initialize(context: Context) {
        if (store != null) return
        val initializedStore = try {
            DiagnosticLogStore(
                directory = File(context.filesDir, "diagnostics"),
                json = Json { ignoreUnknownKeys = true },
            )
        } catch (error: Exception) {
            Timber.tag("FeatureDiagnostics").w(error, "Unable to initialize feature diagnostics")
            return
        }
        store = initializedStore
        focusedCapture = try {
            FocusedDiagnosticCapture(
                File(context.filesDir, "diagnostics/focused"),
                context.getSharedPreferences("focused-diagnostics", Context.MODE_PRIVATE),
            )
        } catch (_: Exception) { null }
        record(
            area = DiagnosticArea.APP,
            name = DiagnosticEventName.APP_STARTED,
            outcome = DiagnosticOutcome.SUCCEEDED,
            attributes = mapOf(
                DiagnosticAttribute.APP_VERSION to BuildConfig.VERSION_NAME,
                DiagnosticAttribute.BUILD_FLAVOR to BuildConfig.FLAVOR,
            ),
        )
    }

    fun record(
        area: DiagnosticArea,
        name: DiagnosticEventName,
        outcome: DiagnosticOutcome,
        durationMs: Long? = null,
        attributes: Map<DiagnosticAttribute, String> = emptyMap(),
    ) {
        recordAcknowledged(
            area = area,
            name = name,
            outcome = outcome,
            durationMs = durationMs,
            attributes = attributes,
        )
    }

    internal fun recordAcknowledged(
        area: DiagnosticArea,
        name: DiagnosticEventName,
        outcome: DiagnosticOutcome,
        durationMs: Long? = null,
        attributes: Map<DiagnosticAttribute, String> = emptyMap(),
    ): Boolean {
        val activeStore = store ?: return false
        val event = DiagnosticEvent(
            timestampEpochMs = System.currentTimeMillis(),
            sessionId = sessionId,
            area = area,
            name = name,
            outcome = outcome,
            durationMs = durationMs,
            attributes = DiagnosticRedactor.sanitize(attributes),
        )
        retainGameState(event)
        focusedCapture?.record(event)
        return try {
            activeStore.append(event)
            true
        } catch (error: Exception) {
            Timber.tag("FeatureDiagnostics").w(error, "Unable to persist diagnostic event")
            false
        }
    }

    // Neither shared scheduler state nor causal lineage belongs in standard logs or game snapshots.
    internal fun recordArtworkScheduler(durationMs: Long, attributes: Map<DiagnosticAttribute, String>) {
        val event = DiagnosticRedactor.sanitizeArtworkScheduler(focusedEvent(durationMs, attributes)) ?: return
        synchronized(artworkBaselineLock) {
            val observation = event.attributes["observation_id"]?.toLongOrNull()
            if (observation != null && observation in artworkObservations) {
                if (event.attributes["stage"] == "RUNNING") {
                    artworkSchedulers[observation] = ArtworkBaseline(event, monotonicMs())
                } else {
                    artworkSchedulers.remove(observation)
                }
            }
            focusedCapture?.recordScheduler(event)
        }
    }

    internal fun recordArtworkCausal(durationMs: Long?, attributes: Map<DiagnosticAttribute, String>) {
        val event = DiagnosticRedactor.sanitizeArtworkCausal(focusedEvent(durationMs, attributes)) ?: return
        synchronized(artworkBaselineLock) {
            val observation = requireNotNull(event.attributes["observation_id"]?.toLongOrNull())
            if (event.attributes["causal_scope"] != "GAME") {
                when (event.attributes["stage"]) {
                    "OBSERVATION_STARTED" -> {
                        if (observation !in artworkObservations) activeArtworkObservationCount++
                        artworkObservations[observation] = ArtworkBaseline(event, monotonicMs())
                        if (artworkObservations.size > MAX_ARTWORK_OBSERVATIONS) {
                            val oldest = artworkObservations.keys.first()
                            artworkObservations.remove(oldest)
                            artworkSchedulers.remove(oldest)
                            artworkBaselineLosses = (artworkBaselineLosses.toLong() + 1).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                            focusedCapture?.markIncomplete()
                        }
                    }
                    "OBSERVATION_ENDED" -> {
                        artworkObservations.remove(observation)
                        artworkSchedulers.remove(observation)
                        activeArtworkObservationCount = (activeArtworkObservationCount - 1).coerceAtLeast(0L)
                        if (activeArtworkObservationCount == 0L) artworkBaselineLosses = 0
                    }
                    else -> if (observation in artworkObservations) {
                        artworkObservations[observation] = ArtworkBaseline(event, monotonicMs())
                    }
                }
            }
            focusedCapture?.record(event)
        }
    }

    private fun focusedEvent(durationMs: Long?, attributes: Map<DiagnosticAttribute, String>) = DiagnosticEvent(
        timestampEpochMs = System.currentTimeMillis(), sessionId = sessionId,
        area = DiagnosticArea.MATCHING, name = DiagnosticEventName.GAME_RESOLUTION,
        outcome = DiagnosticOutcome.STARTED, durationMs = durationMs,
        attributes = DiagnosticRedactor.sanitize(attributes),
    )

    // Per-original schedules use the ordinary focused title filter, but never the standard disk log.
    internal fun recordArtworkSchedule(attributes: Map<DiagnosticAttribute, String>) {
        val capture = focusedCapture ?: return
        val state = capture.state()
        if (!state.enabled || state.full) return
        capture.record(DiagnosticEvent(
            timestampEpochMs = System.currentTimeMillis(),
            sessionId = sessionId,
            area = DiagnosticArea.MATCHING,
            name = DiagnosticEventName.GAME_RESOLUTION,
            outcome = DiagnosticOutcome.STARTED,
            attributes = DiagnosticRedactor.sanitize(attributes),
        ))
    }

    @Synchronized
    private fun retainGameState(event: DiagnosticEvent) {
        val operation = event.attributes[DiagnosticAttribute.OPERATION.wireName]
        val identity = when (operation) {
            "ARTWORK_TRACE" -> event.attributes[DiagnosticAttribute.CORRELATION_ID.wireName]
            "STEAM_CATALOG_RESOLUTION" -> event.attributes[DiagnosticAttribute.PUBLIC_TITLE.wireName]
            "ARTWORK_ORIGINAL" -> event.attributes[DiagnosticAttribute.CORRELATION_ID.wireName]
                ?: event.attributes[DiagnosticAttribute.PUBLIC_URL.wireName]
            "STEAM_STORE_COOLDOWN" -> "shared"
            else -> null
        } ?: return
        val key = "$operation:${event.attributes[DiagnosticAttribute.SOURCE.wireName]}:$identity"
        if (operation == "ARTWORK_TRACE") {
            // Lifecycle/count summaries must not attach one original's content to another URL,
            // or make the last comparison stand for every pair considered for this game.
            event.attributes[DiagnosticAttribute.PUBLIC_URL_ID.wireName]?.let { original ->
                retainSnapshot("$key:original:$original", event.copy(attributes = event.attributes - pairAttributes),
                    replace = event.attributes[DiagnosticAttribute.STAGE.wireName] == "ORIGINAL_FETCHING")
            }
            event.attributes[DiagnosticAttribute.CONFIDENCE.wireName]?.takeIf { it.startsWith("pair=") }?.let { pair ->
                retainSnapshot("$key:$pair", event.copy(attributes = event.attributes - originalAttributes), replace = true)
            }
            retainSnapshot(key, event.copy(attributes = event.attributes - originalAttributes - pairAttributes))
        } else {
            retainSnapshot(key, event, replace = operation == "STEAM_CATALOG_RESOLUTION" ||
                (operation == "ARTWORK_ORIGINAL" && event.attributes[DiagnosticAttribute.STAGE.wireName] in
                    setOf("FETCHING", "DESCRIPTOR_CACHE_HIT")))
        }
        while (gameStates.size > MAX_GAME_STATES) gameStates.remove(gameStates.keys.first())
    }

    private val originalAttributes = setOf(DiagnosticAttribute.PUBLIC_URL, DiagnosticAttribute.PUBLIC_URL_ID,
        DiagnosticAttribute.PROVIDER, DiagnosticAttribute.PUBLIC_CONTENT_ID).map { it.wireName }.toSet()
    private val pairAttributes = setOf(DiagnosticAttribute.CONFIDENCE, DiagnosticAttribute.MATCH_RESULT).map { it.wireName }.toSet()

    private fun retainSnapshot(key: String, event: DiagnosticEvent, replace: Boolean = false) {
        val previous = gameStates.remove(key)
        gameStates[key] = if (replace) event else event.copy(attributes = previous?.attributes.orEmpty() + event.attributes)
    }

    @Synchronized
    internal fun currentGameStates(): List<DiagnosticEvent> = gameStates.values.toList()

    fun recent(limit: Int = 1_000): List<DiagnosticEvent> {
        val activeStore = store ?: return emptyList()
        return try {
            activeStore.recent(limit)
        } catch (error: Exception) {
            Timber.tag("FeatureDiagnostics").w(error, "Unable to read feature diagnostics")
            emptyList()
        }
    }

    fun focusedCaptureState(): FocusedDiagnosticCaptureState = focusedCapture?.state()
        ?: FocusedDiagnosticCaptureState(available = false)

    fun startFocusedCapture(title: String): Boolean = synchronized(artworkBaselineLock) {
        val capture = focusedCapture ?: return@synchronized false
        if (!capture.start(title)) return@synchronized false
        replayArtworkBaselines(capture)
        true
    }

    // Caller holds artworkBaselineLock so new facts cannot overtake the capture cut.
    private fun replayArtworkBaselines(capture: FocusedDiagnosticCapture) {
        if (artworkBaselineLosses > 0) capture.markIncomplete(artworkBaselineLosses)
        val now = monotonicMs()
        val timestamp = System.currentTimeMillis()
        fun baseline(value: ArtworkBaseline): DiagnosticEvent = value.event.copy(
            timestampEpochMs = timestamp,
            attributes = value.event.attributes + mapOf(
                "stage" to "CAPTURE_BASELINE", "baseline_stage" to value.event.attributes.getValue("stage"),
                "snapshot_age_ms" to (now - value.observedAtMs).coerceAtLeast(0L).toString(),
            ),
        )
        // Only current identity-free facts are replayed; no historical starts or successful joins.
        artworkObservations.values.forEach { capture.record(baseline(it)) }
        artworkSchedulers.values.forEach { capture.recordScheduler(baseline(it), baseline = true) }
    }

    fun stopFocusedCapture(): Boolean = focusedCapture?.stop() ?: false

    internal fun focusedCaptureReport(): FocusedDiagnosticCaptureReport = focusedCapture?.report()
        ?: FocusedDiagnosticCaptureReport(focusedCaptureState(), emptyList(), 8L * 1024L * 1024L)

    private fun monotonicMs() = System.nanoTime() / 1_000_000L

    @Synchronized
    fun clear(): Boolean {
        gameStates.clear()
        val activeStore = store ?: return false
        val cleared = try {
            activeStore.clear()
            true
        } catch (error: Exception) {
            Timber.tag("FeatureDiagnostics").w(error, "Unable to clear diagnostics")
            false
        }
        val focusedCleared = synchronized(artworkBaselineLock) {
            val capture = focusedCapture
            val result = capture?.clear() ?: true
            if (result && capture?.state()?.enabled == true) replayArtworkBaselines(capture)
            result
        }
        return focusedCleared && cleared
    }
}
