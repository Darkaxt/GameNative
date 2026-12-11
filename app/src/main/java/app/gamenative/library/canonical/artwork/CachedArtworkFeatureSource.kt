package app.gamenative.library.canonical.artwork

import app.gamenative.library.canonical.ArtworkOperation
import app.gamenative.library.canonical.artworkOperation
import app.gamenative.library.canonical.artworkDispatch
import kotlinx.coroutines.currentCoroutineContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

@Singleton
class CachedArtworkFeatureSource @Inject constructor(
    private val images: ArtworkImageProvider,
    private val cache: ArtworkFeatureCache,
    private val matcher: ArtworkFeatureMatcher,
) : ArtworkFeatureSource {
    private val acquisition = Mutex()

    /** Isolated diagnostic replay: no put/invalidate/flush or production-acquisition events. */
    internal suspend fun inspectOriginal(reference: ArtworkReference): ArtworkOriginalInspection = acquisition.withLock {
        withContext(Dispatchers.IO) {
            var stage = ArtworkAcquisitionStage.INVALID_RESPONSE
            var status: Int? = null
            val encoded = images.inspectOriginal(reference) { value, code -> stage = value; status = code }
                ?: return@withContext ArtworkOriginalInspection(reference, null, stage, status)
            if (!ArtworkImageDecoder.hasSupportedSignature(encoded.bytes, encoded.mimeType)) {
                return@withContext ArtworkOriginalInspection(reference, null, ArtworkAcquisitionStage.SIGNATURE_REJECTED, status)
            }
            stage = ArtworkAcquisitionStage.EXTRACTOR_UNAVAILABLE
            val feature = withContext(Dispatchers.Default) {
                ensureActive()
                val pixels = ArtworkImageDecoder.featurePixels(encoded.bytes, encoded.mimeType) ?: run {
                    stage = ArtworkAcquisitionStage.DECODE_UNAVAILABLE
                    return@withContext null
                }
                matcher.extract(pixels.width, pixels.height, pixels.argb, ArtworkFeatures.hash(encoded.bytes))
            }
            ensureActive()
            ArtworkOriginalInspection(reference, feature,
                if (feature == null) stage else ArtworkAcquisitionStage.FEATURES_READY, status)
        }
    }

    override suspend fun original(reference: ArtworkReference): ArtworkFeatures? {
        artworkOperation(ArtworkOperation.MUTEX_WAIT) { acquisition.lock() }
        try {
            return artworkDispatch(Dispatchers.IO, ArtworkOperation.CACHE_READ) {
                if (ArtworkUrlPolicy.Default.groupingUrl(reference.source, reference.url, reference.steamAppId) == null) return@artworkDispatch null
                artworkOperation(ArtworkOperation.CACHE_READ) { cache.original(reference) }?.let {
                    recordArtworkAcquisition(reference, ArtworkAcquisitionStage.DESCRIPTOR_CACHE_HIT, it.contentHash)
                    return@artworkDispatch it
                }
                val encoded = artworkOperation(ArtworkOperation.FETCH) { images.grouping(reference) }
                    ?: return@artworkDispatch artworkOperation(ArtworkOperation.CACHE_READ) { cache.original(reference, freshOnly = false) }?.also {
                        recordArtworkAcquisition(reference, ArtworkAcquisitionStage.STALE_CACHE_FALLBACK, it.contentHash)
                    }
                if (!ArtworkImageDecoder.hasSupportedSignature(encoded.bytes, encoded.mimeType)) {
                    recordArtworkAcquisition(reference, ArtworkAcquisitionStage.SIGNATURE_REJECTED)
                    artworkOperation(ArtworkOperation.CACHE_WRITE) { cache.invalidate(reference) }
                    artworkOperation(ArtworkOperation.CACHE_FLUSH) { cache.flush() }
                    return@artworkDispatch null
                }
                val content = ArtworkFeatures.hash(encoded.bytes)
                val features = artworkOperation(ArtworkOperation.CACHE_READ) { cache.feature(content) }
                    ?: artworkDispatch(Dispatchers.Default, ArtworkOperation.DECODE) {
                        currentCoroutineContext().ensureActive()
                        val pixels = artworkOperation(ArtworkOperation.DECODE) {
                            ArtworkImageDecoder.featurePixels(encoded.bytes, encoded.mimeType)
                        } ?: run {
                            recordArtworkAcquisition(reference, ArtworkAcquisitionStage.DECODE_UNAVAILABLE, content)
                            return@artworkDispatch null
                        }
                        artworkOperation(ArtworkOperation.EXTRACT) { matcher.extract(pixels.width, pixels.height, pixels.argb, content) }.also {
                            currentCoroutineContext().ensureActive()
                            if (it == null) recordArtworkAcquisition(reference, ArtworkAcquisitionStage.EXTRACTOR_UNAVAILABLE, content)
                        }
                    } ?: run {
                        artworkOperation(ArtworkOperation.CACHE_WRITE) { cache.invalidate(reference) }
                        artworkOperation(ArtworkOperation.CACHE_FLUSH) { cache.flush() }
                        return@artworkDispatch null
                    }
                currentCoroutineContext().ensureActive()
                artworkOperation(ArtworkOperation.CACHE_WRITE) { cache.put(reference, features) }
                recordArtworkAcquisition(reference, ArtworkAcquisitionStage.FEATURES_READY, features.contentHash)
                features
            }
        } finally { acquisition.unlock() }
    }
}
