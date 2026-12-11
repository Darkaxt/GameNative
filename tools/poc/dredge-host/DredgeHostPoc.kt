package app.gamenative.library.canonical

import app.gamenative.data.GameSource
import app.gamenative.data.canonical.*
import app.gamenative.library.canonical.artwork.ArtworkFingerprint
import app.gamenative.library.canonical.artwork.ArtworkUrlPolicy
import app.gamenative.library.canonical.catalog.SteamCatalogNormalization
import java.io.DataInputStream
import java.io.File
import java.util.Properties
import java.util.UUID

/** Host-only synthetic cards; public product IDs are real, ownership and Android execution are not tested. */
object DredgeHostPoc {
    @JvmStatic
    fun main(args: Array<String>) {
        val directory = File(args.single())
        val metadata = Properties().apply { File(directory, "inputs.properties").inputStream().use(::load) }
        fun input(name: String): String = requireNotNull(metadata.getProperty(name))
        fun fingerprint(name: String): ArtworkFingerprint =
            DataInputStream(File(directory, "$name.argb").inputStream().buffered()).use { stream ->
                val width = stream.readInt()
                val height = stream.readInt()
                val pixels = IntArray(width * height) { stream.readInt() }
                check(stream.read() == -1)
                requireNotNull(ArtworkFingerprint.fromArgb(width, height, pixels)) { "$name rejected by actual pHash" }
            }
        val gog = card(GameSource.GOG, input("gog.id"), input("gog.title"), input("gog.cover"))
        val epic = card(
            GameSource.EPIC,
            EpicStableSourceId.encode(input("epic.namespace"), input("epic.item")),
            input("epic.title"), input("epic.cover"),
        )
        val cards = listOf(gog, epic)
        cards.forEach { check(CanonicalGameFamilyProjection.eligible(it)) }
        val comparisonMode = metadata.getProperty("comparison.mode", "originals")
        check(comparisonMode in setOf("originals", "displayed-rectangles"))
        if (comparisonMode == "originals") {
            cards.forEach { check(ArtworkUrlPolicy.Default.originalUrl(it.copies.single().source, it.capsuleImageUrl, null) != null) }
        }
        check(EpicStableSourceId.decode(epic.copies.single().key.stableSourceId) == input("epic.namespace") to input("epic.item"))
        val gogFingerprint = fingerprint("gog")
        val epicFingerprint = fingerprint("epic")
        val artwork = mapOf(gog.canonicalId to gogFingerprint, epic.canonicalId to epicFingerprint)
        val corroborates = gogFingerprint.corroborates(epicFingerprint)
        fun project(gogDeveloper: String, epicDeveloper: String, members: List<CanonicalLibraryCard> = cards,
                    images: Map<CanonicalGameId, ArtworkFingerprint> = artwork): List<CanonicalLibraryCard> =
            CanonicalGameFamilyProjection.project(members, images, mapOf(
                gog.canonicalId to setOf(gogDeveloper), epic.canonicalId to setOf(epicDeveloper),
            ))
        val nativePublic = project(input("gog.nativeDeveloper"), input("epic.developer"))
        val knownPublic = project(input("gog.gamesdbDeveloper"), input("epic.developer"))
        // Separate synthetic positive fixture makes each negative control owning, not a
        // vacuous pass caused by the real pair's already-rejected artwork.
        val controlGog = card(GameSource.GOG, "1000", "Host control title", "")
        val controlEpic = card(GameSource.EPIC, EpicStableSourceId.encode("host-control", "host-item"), "Host control title", "")
        val controlCards = listOf(controlGog, controlEpic)
        val controlArtwork = mapOf(controlGog.canonicalId to gogFingerprint, controlEpic.canonicalId to gogFingerprint)
        fun controlProject(members: List<CanonicalLibraryCard> = controlCards,
                           images: Map<CanonicalGameId, ArtworkFingerprint> = controlArtwork,
                           parties: Map<CanonicalGameId, Set<String>> = emptyMap()): List<CanonicalLibraryCard> =
            CanonicalGameFamilyProjection.project(members, images, parties)
        val positive = controlProject()
        check(positive.size == 1 && positive.single().copies.size == 2)
        val controls = linkedMapOf<String, Boolean>()
        controls["synthetic_positive_fixture_merges"] = positive.single().isPresentationFamily
        controls["different_title_not_merged"] = controlProject(listOf(controlGog, controlEpic.copy(displayName = "Unrelated title"))).size == 2
        controls["sticky_separation_not_merged"] = controlProject(listOf(controlGog, controlEpic.copy(familyGroupingSuppressed = true))).size == 2
        controls["dlc_not_merged"] = controlProject(listOf(controlGog, controlEpic.copy(appType = CanonicalAppType.DLC))).size == 2
        controls["manual_rejection_not_merged"] = controlProject(listOf(controlGog, controlEpic.copy(copies = controlEpic.copies.map {
            it.copy(decisionSource = MatchDecisionSource.USER, confidence = MatchConfidence.REJECTED)
        }))).size == 2
        controls["missing_artwork_not_merged"] = controlProject(images = mapOf(controlGog.canonicalId to gogFingerprint)).size == 2
        controls["distant_hash_not_merged"] = controlProject(images = controlArtwork + (controlEpic.canonicalId to gogFingerprint.copy(bits = gogFingerprint.bits xor Long.MAX_VALUE))).size == 2
        controls["conflicting_developers_not_merged"] = controlProject(parties = mapOf(
            controlGog.canonicalId to setOf("Unrelated developer A"), controlEpic.canonicalId to setOf("Unrelated developer B"),
        )).size == 2
        controls["actual_public_developer_conflict_is_independent_veto"] = controlProject(parties = mapOf(
            controlGog.canonicalId to setOf(input("gog.gamesdbDeveloper")), controlEpic.canonicalId to setOf(input("epic.developer")),
        )).size == 2
        controls["input_order_deterministic"] = project(input("gog.nativeDeveloper"), input("epic.developer"), cards.reversed()) == nativePublic
        controls["input_cards_unmodified"] = cards.all { it.copies.size == 1 && it.memberSteamAppIds.isEmpty() && it.copyCanonicalIds.isEmpty() }
        controls["public_identities_preserved"] = nativePublic.flatMap { it.copies }.map { it.key }.toSet() == cards.flatMap { it.copies }.map { it.key }.toSet()
        controls["no_operations_or_steam_ownership_fabricated"] = nativePublic.all {
            it.steamCollectionAppIds.isEmpty() && it.steamAppId == null && it.copies.all { copy -> copy.capabilities.isEmpty() && !copy.isInstalled }
        }
        if (nativePublic.size == 1) {
            controls["separate_canonical_bindings_preserved"] = nativePublic.single().copyCanonicalIds == cards.associate { it.copies.single().key to it.canonicalId }
            controls["family_contains_both_sources"] = nativePublic.single().ownedSources == setOf(GameSource.GOG, GameSource.EPIC)
            controls["two_member_family_not_identity_collapse"] = nativePublic.single().isPresentationFamily && nativePublic.single().memberSteamAppIds.size == 2
        }
        check(controls.values.all { it }) { "Failed controls: ${controls.filterValues { !it }}" }
        fun quote(value: String): String = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\""
        fun result(values: List<CanonicalLibraryCard>): String = values.joinToString(prefix = "[", postfix = "]") { value ->
            "{\"title\":${quote(value.displayName)},\"presentation_family\":${value.isPresentationFamily},\"copies\":" +
                value.copies.joinToString(prefix = "[", postfix = "]") { copy ->
                    "{\"source\":${quote(copy.source.name)},\"public_stable_id\":${quote(copy.key.stableSourceId)}}"
                } + "}"
        }
        val report = """{
          "scope":"actual production JVM policy; synthetic host cards; no account, Android decoder, repository, ViewModel or tablet acceptance",
          "comparison_mode":${quote(comparisonMode)},
          "original_url_policy_applied":${comparisonMode == "originals"},
          "hash_distance":${java.lang.Long.bitCount(gogFingerprint.bits xor epicFingerprint.bits)},
          "max_distance":${ArtworkFingerprint.MAX_DISTANCE},
          "gog_hash":${quote(java.lang.Long.toHexString(gogFingerprint.bits))},
          "epic_hash":${quote(java.lang.Long.toHexString(epicFingerprint.bits))},
          "gog_dimensions":[${gogFingerprint.width},${gogFingerprint.height}],
          "epic_dimensions":[${epicFingerprint.width},${epicFingerprint.height}],
          "artwork_corroborates":$corroborates,
          "normalized_developers":{"gog_native_public":${quote(SteamCatalogNormalization.developerKey(input("gog.nativeDeveloper")))},"gog_gamesdb":${quote(SteamCatalogNormalization.developerKey(input("gog.gamesdbDeveloper")))},"epic_catalog":${quote(SteamCatalogNormalization.developerKey(input("epic.developer")))}},
          "native_public_metadata_result":${result(nativePublic)},
          "gamesdb_enriched_metadata_result":${result(knownPublic)},
          "controls":${controls.entries.joinToString(prefix = "{", postfix = "}") { quote(it.key) + ":" + it.value }}
        }""".trimIndent()
        File(directory, "result.json").writeText(report)
        println(report)
    }

    private fun card(source: GameSource, stableId: String, title: String, cover: String): CanonicalLibraryCard {
        val id = CanonicalGameId(UUID.nameUUIDFromBytes("host-only:$source:$stableId".toByteArray()).toString())
        val copy = OwnedCopySummary(
            key = OwnedCopyKey(AccountScope("0".repeat(64)), source, stableId), source = source, nativeTitle = title,
            installPath = null, installedSizeBytes = null, branchOrVersion = null, isInstalled = false,
            isDownloading = false, hasPartialDownload = false, updateAvailable = false, isShared = false,
            lastPlayedEpochMs = null, playtimeMinutes = null, capabilities = emptySet(), unavailableReason = null,
            canSeparateMatch = false, matchMethod = MatchMethod.UNMATCHED, confidence = MatchConfidence.UNMATCHED,
            decisionSource = MatchDecisionSource.AUTOMATIC, decisionCandidateSteamAppId = null,
            decisionResolverVersion = 0, decisionRevision = 0,
        )
        return CanonicalLibraryCard(
            key = CanonicalCardKey.Grouped(id), canonicalId = id, displayName = title, appType = CanonicalAppType.GAME,
            iconUrl = "", capsuleImageUrl = cover, headerImageUrl = "", heroImageUrl = "", gridHeroImageScale = 1f,
            aliases = emptySet(), ownedSources = setOf(source), copies = listOf(copy), preferredCopy = null,
            steamCollectionAppIds = emptySet(), isShared = false,
        )
    }
}
