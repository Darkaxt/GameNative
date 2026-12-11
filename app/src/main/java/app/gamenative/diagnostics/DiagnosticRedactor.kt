package app.gamenative.diagnostics

import app.gamenative.data.GameSource
import app.gamenative.library.canonical.ArtworkCausalReason
import app.gamenative.library.canonical.ArtworkCausalStage
import app.gamenative.library.canonical.ArtworkInputChange
import app.gamenative.library.canonical.ArtworkOperation
import app.gamenative.library.canonical.ArtworkSchedulerPhase
import app.gamenative.library.canonical.ArtworkSchedulerStage
import app.gamenative.library.canonical.artwork.ArtworkFeatures
import app.gamenative.library.canonical.artwork.ArtworkUrlPolicy
import java.security.MessageDigest

object DiagnosticRedactor {
    private const val MAX_VALUE_LENGTH = 120
    private const val MAX_PUBLIC_URL_LENGTH = 4_096
    private const val MAX_TYPED_SET_LENGTH = 256
    private const val MAX_COUNT = 1_000_000L
    private const val MAX_DURATION_MS = 86_400_000L

    private val alwaysForbiddenPatterns = listOf(
        Regex("(?i)(?:/storage/|/sdcard/|/data/user/)"),
        Regex("(?i)(?:^|\\s)[a-z]:(?:\\\\|/)"),
        Regex("(?i)bearer\\s+"),
        Regex(
            "(?i)(?:api[_-]?key|access[_-]?token|auth(?:orization|[_-]?token)?|" +
                "password|passwd|token|secret|cookie|session(?:id)?)\\s*[=:]",
        ),
        Regex("(?i)https?://[^/\\s:@]+:[^/@\\s]+@"),
        Regex("eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"),
    )
    private val untypedForbiddenPatterns = listOf(
        Regex("(?i)https?://"),
        Regex("[A-Za-z0-9_-]{32,}"),
    )
    private val typedPublicAttributes = setOf(
        DiagnosticAttribute.STEAM_APP_ID,
        DiagnosticAttribute.STOREFRONT_PRODUCT_ID,
        DiagnosticAttribute.PUBLIC_TITLE,
        DiagnosticAttribute.PUBLIC_URL,
        DiagnosticAttribute.PUBLIC_ROUTE,
        DiagnosticAttribute.PUBLIC_CONTENT_ID,
    )
    private val attributesByWireName = DiagnosticAttribute.entries.associateBy { it.wireName }
    private val causalStages = ArtworkCausalStage.entries.map { it.name }.toSet()
    private val causalReasons = ArtworkCausalReason.entries.map { it.name }.toSet()
    private val inputChanges = ArtworkInputChange.entries.map { it.name }
    private val schedulerStages = ArtworkSchedulerStage.entries.map { it.name }.toSet()
    private val schedulerPhases = ArtworkSchedulerPhase.entries.map { it.name }.toSet()
    private val operations = ArtworkOperation.entries.map { it.name }.toSet()
    private val sources = GameSource.entries.associateBy { it.name }
    private val causalIdentifiers = setOf("observation_id", "owner_id", "collector_epoch", "input_revision",
        "correlation_id", "previous_generation", "next_generation", "origin_generation", "reference_token",
        "waiting_reference_token", "card_token")
    private val causalCounts = setOf("reference_count", "card_count", "copy_count", "eligible_count",
        "added_card_count", "removed_card_count", "added_copy_count", "removed_copy_count")
    private val schedulerIdentifiers = setOf("observation_id", "correlation_id")
    private val schedulerCounts = setOf("acquisition_rank", "reference_count", "producer_rank", "consumer_rank",
        "enqueued_count", "dequeued_count", "completed_count", "queue_size", "queue_high_water",
        "index_progress", "index_total", "preparation_progress", "preparation_total", "producer_progress",
        "producer_total", "consumer_progress", "consumer_total")
    private val schedulerDurations = setOf("preparation_elapsed_ms", "producer_elapsed_ms", "consumer_elapsed_ms",
        "preparation_operation_elapsed_ms", "producer_operation_elapsed_ms", "consumer_operation_elapsed_ms", "snapshot_age_ms")
    private val phaseAttributes = setOf("preparation_phase", "producer_phase", "consumer_phase")
    private val operationAttributes = setOf("preparation_operation", "producer_operation", "consumer_operation",
        "preparation_completed_operation", "producer_completed_operation", "consumer_completed_operation")

    fun sanitize(attributes: Map<DiagnosticAttribute, String>): Map<String, String> =
        attributes.entries.associate { (key, rawValue) ->
            key.wireName to sanitizeValue(key, rawValue)
        }

    internal fun sanitizePersisted(attributes: Map<String, String>): Map<String, String> =
        attributes.mapNotNull { (wireName, rawValue) ->
            attributesByWireName[wireName]?.let { attribute ->
                wireName to sanitizeValue(attribute, rawValue)
            }
        }.toMap()

    /** Shared causal facts cannot acquire an identity merely by injecting a public attribute. */
    internal fun sanitizeArtworkCausal(event: DiagnosticEvent): DiagnosticEvent? {
        val safe = sanitizePersisted(event.attributes)
        if (safe["operation"] != "ARTWORK_CAUSAL") return null
        val stage = safe["stage"]?.takeIf { it in causalStages } ?: return null
        val reason = safe["reason"]?.takeIf { it in causalReasons } ?: return null
        val scope = safe["causal_scope"] ?: "SHARED"
        if (scope != "SHARED" && scope != "GAME") return null
        val title = if (scope == "GAME") safe["public_title"]?.takeIf { it.isNotBlank() && it != "[redacted]" }
            ?: return null else null
        val source = if (scope == "GAME") safe["source"]?.let(sources::get) ?: return null else null
        val attributes = buildMap {
            safe.forEach { (key, value) ->
                when {
                    key == "operation" || key == "stage" || key == "reason" || key == "causal_scope" -> put(key, value)
                    key in causalIdentifiers -> nonnegative(value)?.let { put(key, it) }
                    key in causalCounts -> nonnegative(value, MAX_COUNT)?.let { put(key, it) }
                    key == "snapshot_age_ms" -> nonnegative(value)?.let { put(key, it) }
                    key == "baseline_stage" && value in causalStages -> put(key, value)
                    key == "work_operation" && value in operations -> put(key, value)
                    key == "change_categories" -> {
                        val changes = value.split(',')
                        if (changes.all { it in inputChanges }) {
                            put(key, inputChanges.filter { it in changes }.joinToString(","))
                        }
                    }
                }
            }
            if (scope == "GAME") {
                put("public_title", requireNotNull(title))
                put("source", requireNotNull(source).name)
                val provider = safe["provider"]?.let(sources::get)
                val url = safe["public_url"]
                val steamAppId = safe["steam_app_id"]?.toIntOrNull()?.takeIf { it > 0 }
                if (provider != null && url != null && ArtworkUrlPolicy.Default.groupingUrl(provider, url, steamAppId) != null) {
                    put("public_url", url)
                    put("public_url_id", ArtworkFeatures.hash(url.toByteArray()).take(16))
                    put("provider", provider.name)
                    steamAppId?.let { put("steam_app_id", it.toString()) }
                }
            }
        }
        if (attributes["observation_id"] == null || attributes["correlation_id"] == null) return null
        return event.copy(area = DiagnosticArea.MATCHING, name = DiagnosticEventName.GAME_RESOLUTION,
            outcome = causalOutcome(stage, reason), durationMs = event.durationMs?.coerceIn(0L, MAX_DURATION_MS),
            attributes = attributes)
    }

    internal fun sanitizeArtworkScheduler(event: DiagnosticEvent, allowSnapshot: Boolean = false): DiagnosticEvent? {
        val safe = sanitizePersisted(event.attributes)
        if (safe["operation"] != "ARTWORK_SCHEDULER") return null
        val stage = safe["stage"] ?: return null
        if (stage !in schedulerStages && !(allowSnapshot && stage in setOf("CAPTURE_SNAPSHOT", "CAPTURE_BASELINE"))) return null
        val attributes = safe.mapNotNull { (key, value) ->
            when {
                key == "operation" || key == "stage" -> key to value
                key == "baseline_stage" && value in schedulerStages -> key to value
                key in phaseAttributes && value in schedulerPhases -> key to value
                key in operationAttributes && value in operations -> key to value
                key in schedulerIdentifiers -> nonnegative(value)?.let { key to it }
                key in schedulerCounts -> nonnegative(value, MAX_COUNT)?.let { key to it }
                key == "snapshot_age_ms" -> nonnegative(value)?.let { key to it }
                key in schedulerDurations -> nonnegative(value, MAX_DURATION_MS)?.let { key to it }
                else -> null
            }
        }.toMap()
        if (attributes["correlation_id"] == null) return null
        val outcome = when (stage) {
            "FINISHED" -> DiagnosticOutcome.SUCCEEDED
            "CANCELLED" -> DiagnosticOutcome.SKIPPED
            "FAILED" -> DiagnosticOutcome.FAILED
            "CAPTURE_SNAPSHOT" -> event.outcome
            else -> DiagnosticOutcome.STARTED
        }
        return event.copy(area = DiagnosticArea.MATCHING, name = DiagnosticEventName.GAME_RESOLUTION,
            outcome = outcome, durationMs = event.durationMs?.coerceIn(0L, MAX_DURATION_MS), attributes = attributes)
    }

    fun correlationId(raw: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
        return digest.take(6).joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun nonnegative(value: String, maximum: Long = Long.MAX_VALUE): String? =
        value.toLongOrNull()?.takeIf { it >= 0L }?.coerceAtMost(maximum)?.toString()

    private fun causalOutcome(stage: String, reason: String): DiagnosticOutcome = when {
        stage in setOf("CAPTURE_BASELINE", "OBSERVATION_STARTED", "OBSERVATION_END_INTENT", "REPLACE_INTENT",
            "WORKER_STARTED", "WORKER_CANCEL_REQUESTED", "ACQUISITION_STARTED", "ACQUISITION_RESUMED", "ACQUISITION_CANCEL_REQUESTED",
            "COOLDOWN_STARTED", "CONSUMPTION_STARTED", "OPERATION_STARTED") -> DiagnosticOutcome.STARTED
        stage in setOf("CONSUMPTION_PENDING", "COOLDOWN_SUPPRESSED", "ACQUISITION_RETAINED",
            "ACQUISITION_REUSED", "FRONTIER_RETAINED") -> DiagnosticOutcome.DEFERRED
        stage in setOf("ACQUISITION_COMPLETED", "OPERATION_COMPLETED", "OBSERVATION_ENDED", "WORKER_TERMINATED") &&
            reason in setOf("UPSTREAM_FAILED", "WORKER_FAILED", "IO_FAILED", "RENDER_FAILED") -> DiagnosticOutcome.FAILED
        stage in setOf("ACQUISITION_COMPLETED", "OPERATION_COMPLETED") &&
            reason in setOf("UNAVAILABLE", "TIMED_OUT") -> DiagnosticOutcome.UNAVAILABLE
        stage in setOf("OBSERVATION_ENDED", "WORKER_TERMINATED") &&
            reason !in setOf("FINISHED", "UPSTREAM_COMPLETED") -> DiagnosticOutcome.SKIPPED
        stage == "COOLDOWN_DISCARDED" -> DiagnosticOutcome.SKIPPED
        else -> DiagnosticOutcome.SUCCEEDED
    }

    private fun sanitizeValue(attribute: DiagnosticAttribute, rawValue: String): String {
        val singleLine = rawValue.replace(Regex("[\\r\\n\\t]+"), " ").trim()
        if (alwaysForbiddenPatterns.any { it.containsMatchIn(singleLine) }) return "[redacted]"
        if (attribute !in typedPublicAttributes && untypedForbiddenPatterns.any { it.containsMatchIn(singleLine) }) {
            return "[redacted]"
        }
        val limit = when (attribute) {
            DiagnosticAttribute.PUBLIC_URL -> MAX_PUBLIC_URL_LENGTH
            DiagnosticAttribute.CHANGE_CATEGORIES -> MAX_TYPED_SET_LENGTH
            else -> MAX_VALUE_LENGTH
        }
        return singleLine.take(limit)
    }
}
