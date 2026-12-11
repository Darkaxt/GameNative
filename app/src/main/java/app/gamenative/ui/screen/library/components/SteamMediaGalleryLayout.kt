package app.gamenative.ui.screen.library.components

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

internal data class SteamMediaGalleryLayout(
    val galleryWidth: Dp,
    val viewportHeight: Dp,
    val totalHeight: Dp,
    val showThumbnailRail: Boolean,
)

internal fun steamMediaGalleryLayout(
    availableWidth: Dp,
    availableHeight: Dp,
    maxGalleryWidth: Dp,
    mediaCount: Int,
): SteamMediaGalleryLayout {
    val requiredRailHeight = STEAM_MEDIA_THUMBNAIL_RAIL_HEIGHT + STEAM_MEDIA_GALLERY_SPACING
    val showThumbnailRail = mediaCount > 1 && availableHeight >= requiredRailHeight
    val railHeight = if (showThumbnailRail) requiredRailHeight else 0.dp
    val viewportHeightLimit = (availableHeight - railHeight).coerceAtLeast(0.dp)
    val galleryWidth = minOf(
        availableWidth.coerceAtLeast(0.dp),
        maxGalleryWidth.coerceAtLeast(0.dp),
        viewportHeightLimit * STEAM_MEDIA_ASPECT_RATIO,
    )
    val viewportHeight = galleryWidth / STEAM_MEDIA_ASPECT_RATIO
    return SteamMediaGalleryLayout(
        galleryWidth = galleryWidth,
        viewportHeight = viewportHeight,
        totalHeight = viewportHeight + railHeight,
        showThumbnailRail = showThumbnailRail,
    )
}

internal const val STEAM_MEDIA_ASPECT_RATIO = 16f / 9f
internal val STEAM_MEDIA_GALLERY_SPACING = 8.dp
internal val STEAM_MEDIA_THUMBNAIL_RAIL_HEIGHT = 76.dp
