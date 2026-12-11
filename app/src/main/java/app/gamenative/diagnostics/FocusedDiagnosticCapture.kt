package app.gamenative.diagnostics

import android.content.SharedPreferences
import java.io.File
import kotlinx.serialization.json.Json

data class FocusedDiagnosticCaptureState(
    val title: String = "",
    val enabled: Boolean = false,
    val full: Boolean = false,
    val writeFailures: Int = 0,
    val available: Boolean = true,
)

internal data class FocusedDiagnosticCaptureReport(
    val state: FocusedDiagnosticCaptureState,
    val events: List<DiagnosticEvent>,
    val maxBytes: Long,
)

internal class FocusedDiagnosticCapture(
    directory: File,
    private val preferences: SharedPreferences,
    private val maxBytes: Long = 8L * 1024L * 1024L,
    private val monotonicClockMs: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val store = DiagnosticLogStore(directory, json, maxFileBytes = maxBytes, maxFiles = 1)
    private val urls = mutableSetOf<String>()
    private val contents = mutableSetOf<String>()
    private class SchedulerSnapshot(val event: DiagnosticEvent, val receivedAtMs: Long, var lastPersistedAtMs: Long? = null)
    private class SchedulerTrack(val generation: String, var snapshot: SchedulerSnapshot) {
        var lastWriteAtMs: Long? = null
        var lastFullQueueSend: Pair<String?, String?>? = null
        val operationsStarted = mutableSetOf<String>()
        val operationsCompleted = mutableSetOf<String>()
    }
    private val schedulers = linkedMapOf<String, SchedulerTrack>()
    @Volatile
    private var state = FocusedDiagnosticCaptureState(
        title = preferences.getString("title", "").orEmpty(),
        enabled = preferences.getBoolean("enabled", false),
        full = preferences.getBoolean("full", false),
    )

    fun state(): FocusedDiagnosticCaptureState = state

    @Synchronized
    fun start(title: String): Boolean {
        val safe = DiagnosticRedactor.sanitize(mapOf(DiagnosticAttribute.PUBLIC_TITLE to title))
            .getValue(DiagnosticAttribute.PUBLIC_TITLE.wireName)
        if (safe.isBlank() || safe == "[redacted]") return false
        resetScheduler()
        return try {
            store.clear()
            urls.clear()
            contents.clear()
            state = FocusedDiagnosticCaptureState(title = safe, enabled = true)
            check(save())
            true
        } catch (_: Exception) {
            state = state.copy(enabled = false)
            failed()
            false
        }
    }

    @Synchronized
    fun stop(): Boolean {
        flushSchedulerSnapshots()
        state = state.copy(enabled = false)
        return try { check(save()); true } catch (_: Exception) { failed(); false }
    }

    @Synchronized
    fun record(event: DiagnosticEvent) {
        if (!state.enabled || state.full || state.title.isBlank()) return
        val safe = event.copy(attributes = DiagnosticRedactor.sanitizePersisted(event.attributes))
        val attributes = safe.attributes
        // Shared evidence has dedicated boundaries and cannot seed per-game associations.
        when (attributes["operation"]) {
            "ARTWORK_SCHEDULER" -> return
            "ARTWORK_CAUSAL" -> { recordCausal(safe); return }
        }
        val title = attributes["public_title"]
        val url = attributes["public_url_id"]
        val content = attributes["public_content_id"]
        val selected = if (title != null) title.contains(state.title, ignoreCase = true) else
            (url != null && url in urls) || content?.split('/')?.any { it in contents } == true
        if (!selected && event.name != DiagnosticEventName.APP_STARTED) return
        if (append(safe)) {
            url?.takeIf { DIGEST.matches(it) }?.let(urls::add)
            content?.takeIf { DIGEST.matches(it) }?.let(contents::add)
        }
    }

    private fun recordCausal(event: DiagnosticEvent) {
        val safe = DiagnosticRedactor.sanitizeArtworkCausal(event) ?: return
        if (safe.attributes["causal_scope"] == "GAME" &&
            safe.attributes["public_title"]?.contains(state.title, ignoreCase = true) != true) return
        if (safe.attributes["stage"] in CANCELLATION_INTENTS) {
            // Retain the real precancel frontier before cleanup replaces it with flush/join work.
            flushSchedulerSnapshots(safe.attributes["observation_id"])
        }
        // Causal boundaries never use the ordinary scheduler's two-second progress throttle.
        if (!state.full) append(safe)
        if (safe.attributes["stage"] == "OBSERVATION_ENDED" && safe.attributes["causal_scope"] != "GAME") {
            schedulers.remove(safe.attributes["observation_id"])
        }
    }

    @Synchronized
    internal fun recordScheduler(event: DiagnosticEvent, baseline: Boolean = false) {
        if (!state.enabled || state.full || state.title.isBlank()) return
        val safe = DiagnosticRedactor.sanitizeArtworkScheduler(event, allowSnapshot = baseline) ?: return
        val now = monotonicClockMs()
        val attributes = safe.attributes
        val observation = attributes["observation_id"] ?: "0"
        val generation = attributes.getValue("correlation_id")
        val previousTrack = schedulers[observation]?.takeIf { it.generation == generation }
        val previous = previousTrack?.snapshot?.event?.attributes
        val snapshot = SchedulerSnapshot(safe, now)
        val track = previousTrack ?: SchedulerTrack(generation, snapshot).also {
            schedulers[observation] = it
            if (schedulers.size > MAX_SCHEDULERS) {
                schedulers.remove(schedulers.keys.first())
                failed()
            }
        }
        track.snapshot = snapshot
        val generationChanged = previous == null
        val terminalBoundary = attributes["stage"] in TERMINAL_STAGES && previous?.get("stage") != attributes["stage"]
        val fullQueueSend = if (attributes["producer_phase"] == "QUEUE_SEND" && attributes["queue_size"] == "64")
            attributes["correlation_id"] to attributes["producer_rank"] else null
        val newFullQueueSend = fullQueueSend != null && fullQueueSend != track.lastFullQueueSend
        var operationBoundary = false
        for (lane in LANES) {
            val operation = attributes["${lane}_operation"]
            if (operation != null && operation != "IDLE" && track.operationsStarted.add("$lane:$operation")) {
                operationBoundary = true
            }
            val completed = attributes["${lane}_completed_operation"]?.takeUnless { it == "IDLE" }
                ?: previous?.get("${lane}_operation")?.takeIf { operation == "IDLE" && it != "IDLE" }
            if (completed != null && track.operationsCompleted.add("$lane:$completed")) operationBoundary = true
        }
        val lastWrite = track.lastWriteAtMs
        // The first start/outcome of each fixed operation is forced, not every feature's callbacks.
        if (generationChanged || terminalBoundary || newFullQueueSend || operationBoundary ||
            lastWrite == null || now - lastWrite >= SCHEDULER_INTERVAL_MS) {
            track.lastWriteAtMs = now
            if (fullQueueSend != null) track.lastFullQueueSend = fullQueueSend
            if (append(safe)) snapshot.lastPersistedAtMs = now
        }
    }

    @Synchronized
    fun report(): FocusedDiagnosticCaptureReport {
        flushSchedulerSnapshots()
        val events = try {
            check(store.bytesOnDisk() <= maxBytes)
            store.recent(Int.MAX_VALUE) { failed() }.mapNotNull {
                val safe = it.copy(attributes = DiagnosticRedactor.sanitizePersisted(it.attributes))
                when (safe.attributes["operation"]) {
                    "ARTWORK_SCHEDULER" -> DiagnosticRedactor.sanitizeArtworkScheduler(safe, allowSnapshot = true)
                    "ARTWORK_CAUSAL" -> DiagnosticRedactor.sanitizeArtworkCausal(safe)
                    else -> safe
                }
            }
        } catch (_: Exception) { failed(); emptyList() }
        return FocusedDiagnosticCaptureReport(state, events, maxBytes)
    }

    @Synchronized
    fun clear(): Boolean {
        resetScheduler()
        return try {
            store.clear()
            urls.clear()
            contents.clear()
            state = state.copy(full = false, writeFailures = 0)
            check(save())
            true
        } catch (_: Exception) { failed(); false }
    }

    @Synchronized
    internal fun markIncomplete(count: Int = 1) = failed(count)

    private fun flushSchedulerSnapshots(observation: String? = null) {
        if (!state.enabled || state.full) return
        val tracks = if (observation == null) schedulers.values.toList() else listOfNotNull(schedulers[observation])
        val now = monotonicClockMs()
        for (track in tracks) {
            if (state.full) break
            val snapshot = track.snapshot
            val lastPersistedAt = snapshot.lastPersistedAtMs
            val attributes = snapshot.event.attributes
            val running = attributes["stage"] == "RUNNING" ||
                (attributes["stage"] == "CAPTURE_BASELINE" && attributes["baseline_stage"] == "RUNNING")
            if (!running) {
                // A failed terminal write may be retried, but never relabelled as ongoing execution.
                if (lastPersistedAt == null && append(snapshot.event)) snapshot.lastPersistedAtMs = now
                continue
            }
            if (lastPersistedAt == now) continue
            val initialAge = if (attributes["stage"] == "CAPTURE_BASELINE")
                attributes["snapshot_age_ms"]?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L else 0L
            val additionalAge = (now - snapshot.receivedAtMs).coerceAtLeast(0L)
            val age = if (initialAge > Long.MAX_VALUE - additionalAge) Long.MAX_VALUE else initialAge + additionalAge
            val event = snapshot.event.copy(
                timestampEpochMs = System.currentTimeMillis(),
                attributes = attributes + mapOf("stage" to "CAPTURE_SNAPSHOT", "snapshot_age_ms" to age.toString()),
            )
            // All execution durations remain measured at observation, never advanced at export.
            track.lastWriteAtMs = now
            if (append(event)) snapshot.lastPersistedAtMs = now
        }
    }

    private fun resetScheduler() = schedulers.clear()

    private fun append(event: DiagnosticEvent): Boolean = try {
        if (store.appendIfFits(event)) true else {
            state = state.copy(full = true)
            check(save())
            false
        }
    } catch (_: Exception) { failed(); false }

    private fun save(): Boolean = preferences.edit().putString("title", state.title)
        .putBoolean("enabled", state.enabled).putBoolean("full", state.full).commit()

    private fun failed(count: Int = 1) {
        state = state.copy(writeFailures = (state.writeFailures.toLong() + count.coerceAtLeast(0))
            .coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }

    private companion object {
        val DIGEST = Regex("[a-f0-9]{16}")
        const val SCHEDULER_INTERVAL_MS = 2_000L
        const val MAX_SCHEDULERS = 512
        val LANES = listOf("preparation", "producer", "consumer")
        val TERMINAL_STAGES = setOf("FINISHED", "CANCELLED", "FAILED")
        val CANCELLATION_INTENTS = setOf("REPLACE_INTENT", "WORKER_CANCEL_REQUESTED", "OBSERVATION_END_INTENT",
            "ACQUISITION_CANCEL_REQUESTED")
    }
}
