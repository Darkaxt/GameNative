package app.gamenative.ui.screen.library.components

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SteamMediaGalleryLayoutTest {
    @Test
    fun fitsViewportSelectorAndSpacingWithinFiniteOverviewHeight() {
        val layout = steamMediaGalleryLayout(
            availableWidth = 960.dp,
            availableHeight = 300.dp,
            maxGalleryWidth = 960.dp,
            mediaCount = 2,
        )

        assertEquals(384.dp, layout.galleryWidth)
        assertEquals(216.dp, layout.viewportHeight)
        assertEquals(300.dp, layout.totalHeight)
        assertTrue(layout.showThumbnailRail)
    }

    @Test
    fun staysWithinPhoneWidthWithoutStretchingPastItsBounds() {
        val layout = steamMediaGalleryLayout(
            availableWidth = 320.dp,
            availableHeight = 500.dp,
            maxGalleryWidth = 960.dp,
            mediaCount = 2,
        )

        assertEquals(320.dp, layout.galleryWidth)
        assertTrue(layout.totalHeight <= 500.dp)
        assertTrue(layout.galleryWidth <= 320.dp)
    }

    @Test
    fun suppressesThumbnailRailWhenFiniteHeightCannotFitIt() {
        val availableHeight = 80.dp

        val layout = steamMediaGalleryLayout(
            availableWidth = 960.dp,
            availableHeight = availableHeight,
            maxGalleryWidth = 960.dp,
            mediaCount = 2,
        )

        assertFalse(layout.showThumbnailRail)
        assertEquals(layout.viewportHeight, layout.totalHeight)
        assertTrue(layout.viewportHeight > 0.dp)
        assertTrue(layout.totalHeight <= availableHeight)
    }
}
