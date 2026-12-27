package sk.brock.nahravac.hudba.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val H = 2408

private val SPEC = SoundSpec(query = "Glass Piano Hall Almost June", title = "Glass Piano Hall", artist = "Almost June")

private fun item(text: String, top: Int, row: Box?) =
    ScreenText(text, null, null, Box(200, top, 700, top + 45), row)

/** Výsledky hľadania, ako by ich vrátil panel zvukov (rozloženie panelu z mobilu zatiaľ nemáme). */
private fun panel(): List<ScreenText> {
    val sped = Box(0, 800, 1080, 950)
    val right = Box(0, 980, 1080, 1130)
    val cover = Box(0, 1160, 1080, 1310)
    return listOf(
        item("Glass Piano Hall (Sped Up)", 820, sped),
        item("Almost June · 00:45", 875, sped),
        item("Glass Piano Hall", 1000, right),
        item("Almost June · 01:00", 1055, right),
        item("Use", 1030, right),
        item("1.2M videos", 1100, right),
        item("Glass Piano Hall", 1180, cover),
        item("Evening Piano Players", 1235, cover),
    )
}

class SoundTest {
    @Test
    fun normalizesAccentsAndFeat() {
        assertEquals("piesen o laske", TextNorm.norm("Pieseň o láske!"))
        assertEquals("beautiful things", TextNorm.norm("Beautiful Things (feat. Someone)"))
        assertEquals("beautiful things", TextNorm.norm("Beautiful Things ft. Someone"))
    }

    @Test
    fun versionWordsCountOnlyWhenNotExpected() {
        assertEquals(listOf("sped up"), TextNorm.extraVersionWords("Glass Piano Hall (Sped Up)", SPEC.expectedText))
        assertTrue(TextNorm.extraVersionWords("Live Your Life", "live your life").isEmpty())
        assertTrue(TextNorm.extraVersionWords("Deliver Me", "").isEmpty())
    }

    @Test
    fun parsesRows() {
        val rows = RowParser.parse(panel(), H)
        assertEquals(3, rows.size)
        assertEquals("Glass Piano Hall", rows[1].title)
        assertEquals("Almost June", rows[1].artist)
    }

    @Test
    fun picksOnlyTheExactRow() {
        val match = SoundMatch.match(RowParser.parse(panel(), H), SPEC)!!
        assertEquals(980, match.box.top)
    }

    @Test
    fun neverTakesTheClosestOne() {
        val rows = RowParser.parse(panel(), H).filter { it.box.top != 980 }
        assertNull(SoundMatch.match(rows, SPEC))
    }

    @Test
    fun acceptsArtistAliasAndExtraArtists() {
        assertTrue(SoundMatch.fits(SoundRow("Glass Piano Hall", "Almost June, Other Person", Box(0, 0, 1, 1)), SPEC))
        val alias = SPEC.copy(artistAliases = listOf("A. June"))
        assertTrue(SoundMatch.fits(SoundRow("Glass Piano Hall", "A. June", Box(0, 0, 1, 1)), alias))
        assertFalse(SoundMatch.fits(SoundRow("Glass Piano Hall", "Almost Juniper", Box(0, 0, 1, 1)), SPEC))
    }

    @Test
    fun splitsNameByArtistDescription() {
        val row = Box(0, 980, 1080, 1130)
        val rows = RowParser.parse(listOf(ScreenText(null, "Glass Piano Hall by Almost June", null, Box(0, 990, 900, 1100), row)), H)
        assertTrue(SoundMatch.fits(rows.single(), SPEC))
    }

    @Test
    fun wholePanelIsNotARow() {
        val panel = Box(0, 200, 1080, 2300)
        assertTrue(RowParser.parse(listOf(item("Glass Piano Hall", 400, panel)), H).isEmpty())
    }
}
