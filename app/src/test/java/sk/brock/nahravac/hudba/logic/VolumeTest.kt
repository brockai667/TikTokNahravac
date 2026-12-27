package sk.brock.nahravac.hudba.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private val ADDED = Labels.TIKTOK.addedSlider
private val ORIGINAL = Labels.TIKTOK.originalSlider
private val ALL = ADDED + ORIGINAL

private val SLIDERS = listOf(
    Slider(Box(200, 1800, 900, 1860), null, 0f, 200f, 100f),
    Slider(Box(200, 1950, 900, 2010), null, 0f, 200f, 100f),
)
private val TEXTS = listOf(
    ScreenText("Added sound", null, null, Box(200, 1750, 500, 1790)),
    ScreenText("Original sound", null, null, Box(200, 1900, 500, 1940)),
)

class VolumeTest {
    @Test
    fun readsPercentTexts() {
        assertEquals(50, Volume.parsePercent("50%"))
        assertEquals(30, Volume.parsePercent("Original sound, 30 percent"))
        assertEquals(70, Volume.parsePercent("70"))
        assertNull(Volume.parsePercent("Added sound"))
        assertNull(Volume.parsePercent(null))
    }

    @Test
    fun convertsSliderRanges() {
        assertEquals(0.5f, Volume.progressFor(50, 0f, 1f), 0.001f)
        assertEquals(50f, Volume.progressFor(50, 0f, 200f), 0.001f)
        assertEquals(5f, Volume.progressFor(50, 0f, 10f), 0.001f)
        assertEquals(50, Volume.read(Slider(Box(0, 0, 1, 1), null, 0f, 1f, 0.5f)))
        assertNull(Volume.read(Slider(Box(0, 0, 1, 1), null, 0f, 0f, 0f)))
        assertTrue(Volume.close(52, 50))
        assertTrue(!Volume.close(60, 50))
        assertTrue(!Volume.close(null, 50))
    }

    @Test
    fun picksSliderByItsLabel() {
        assertEquals(0, Volume.pick(SLIDERS, TEXTS, ADDED, ALL))
        assertEquals(1, Volume.pick(SLIDERS, TEXTS, ORIGINAL, ALL))
    }

    @Test
    fun unlabelledSlidersAreNotGuessed() {
        assertNull(Volume.pick(SLIDERS, emptyList(), ADDED, ALL))
    }
}
