package sk.brock.nahravac.hudba.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

private fun utc(s: String) = Instant.parse(s).toEpochMilli()

class RulesTest {
    @Test
    fun timeWindows() {
        assertTrue(Gates.inMinuteWindow(36))
        assertTrue(Gates.inMinuteWindow(50))
        assertFalse(Gates.inMinuteWindow(35))
        assertFalse(Gates.inMinuteWindow(51))
        assertTrue(Gates.inMinuteWindow(2, 55, 5))
        assertTrue(Gates.inNightBlock(4, 0))
        assertFalse(Gates.inNightBlock(5, 31))
        assertFalse(Gates.inNightBlock(15, 40))
        assertTrue(Gates.batteryOk(5, true))
        assertFalse(Gates.batteryOk(19, false))
    }

    @Test
    fun recognisesTheOtherRecorder() {
        assertEquals(Neighbour.CLIPPING, Gates.neighbour("0.12.3-clip"))
        assertEquals(Neighbour.MAIN, Gates.neighbour("0.6.3"))
        assertEquals(Neighbour.NONE, Gates.neighbour(null))
    }

    @Test
    fun staysAwayFromClippingSlots() {
        val json = """{"phone_posts":[],"chatdiff":{"videos":[{"created_at":"2026-12-26T20:00:00.000Z"}]},
            "clutchdiff":{"videos":[{"created_at":"2026-12-27T17:00:00.000Z"}]},"submits":[]}"""
        val times = Gates.clippingTimes(json)
        assertFalse(Gates.clippingClear(times, utc("2026-12-27T16:45:00Z")))
        assertTrue(Gates.clippingClear(times, utc("2026-12-27T16:39:00Z")))
        assertFalse(Gates.clippingClear(times, utc("2026-12-27T17:49:00Z")))
        assertTrue(Gates.clippingClear(times, utc("2026-12-27T17:51:00Z")))
        assertNull(Gates.clippingTimes("<html>"))
        assertNull(Gates.clippingTimes("{}"))
        assertFalse(Gates.clippingClear(null, utc("2026-12-27T12:00:00Z")))
    }

    @Test
    fun startsOnlyFromHomeAfterQuietTime() {
        val home = setOf("com.sec.android.app.launcher", "sk.brock.terminal")
        assertTrue(Gates.frontClear("sk.brock.terminal", home, null))
        assertFalse(Gates.frontClear("com.zhiliaoapp.musically", home, null))
        assertFalse(Gates.frontClear(null, home, null))
        assertFalse(Gates.frontClear("sk.brock.terminal", home, 60_000))
        assertTrue(Gates.frontClear("sk.brock.terminal", home, 181_000))
    }

    @Test
    fun whatHappensWhenSoundFails() {
        assertEquals(NextAction.CONTINUE, SoundRules.next(SoundOutcome.VERIFIED, true, 0))
        assertEquals(NextAction.USE_FULL, SoundRules.next(SoundOutcome.MISSING, false, 0))
        assertEquals(NextAction.SKIP_NO_SOUND, SoundRules.next(SoundOutcome.MISSING, true, 0))
        assertEquals(NextAction.RETRY_LATER, SoundRules.next(SoundOutcome.UI_ERROR, false, 1))
        assertEquals(NextAction.USE_FULL, SoundRules.next(SoundOutcome.UI_ERROR, false, 2))
        assertEquals(NextAction.BLOCK, SoundRules.next(SoundOutcome.OTHER_STUCK, false, 0))
        assertEquals(NextAction.BLOCK, SoundRules.next(SoundOutcome.UNREADABLE, false, 0))
    }

    @Test
    fun deadSongsAreSkipped() {
        val spec = SoundSpec("q", "First", artist = "A", fallback = listOf(SoundSpec("q", "Second", artist = "B")))
        val left = SoundRules.usable(spec) { if (it == "first|a") 3 else 0 }
        assertEquals(listOf("Second"), left.map { it.title })
    }

    @Test
    fun remoteLabelsCannotTouchFinalOrForbiddenButtons() {
        assertTrue(Labels.forbidden("Your Story"))
        assertTrue(Labels.forbidden("Add to your story"))
        assertFalse(Labels.safe("Post"))
        assertFalse(Labels.safe("share"))
        assertEquals(listOf("Add sound"), Labels.merge(Labels.TIKTOK, mapOf("open" to listOf("Post", "Your Story"))).open)
        assertEquals(listOf("Pridať zvuk"), Labels.merge(Labels.TIKTOK, mapOf("open" to listOf("Pridať zvuk", "Post"))).open)
        for (set in listOf(Labels.TIKTOK, Labels.INSTAGRAM, Labels.YOUTUBE)) {
            val all = set.open + set.none + set.search + set.use + set.remove + set.volume
            assertTrue(all.all { Labels.safe(it) })
        }
    }

    @Test
    fun recognisesAccounts() {
        val keys = Accounts.keys("@min.dblowndaily")
        assertEquals(listOf("mindblowndaily"), keys)
        assertTrue(Accounts.matches("@min.dblowndaily", keys))
        assertFalse(Accounts.matches("@clutchdiff", keys))
        assertFalse(Accounts.matches("min", keys))
        assertTrue(Accounts.keys("@ab").isEmpty())
    }

    @Test
    fun onlyTheExactAccountCountsAsSwitched() {
        val keys = Accounts.keys("@curiodaily")
        assertTrue(Accounts.exact("@CurioDaily", keys))
        assertFalse(Accounts.exact("curiodaily2", keys))
        assertFalse(Accounts.exact("curio", keys))
        assertFalse(Accounts.exact("second account @curiodaily", keys))
        assertFalse(Accounts.exact(null, keys))
        assertTrue(Accounts.row("curiodaily, selected", keys))
        assertFalse(Accounts.row("curiodaily2, selected", keys))
        assertTrue(Accounts.cutRow("curioda…", keys))
        assertFalse(Accounts.cutRow("curioda", keys))
        assertFalse(Accounts.cutRow("cur…", keys))
    }

    @Test
    fun paidAndPermissionButtonsAreForbidden() {
        for (s in listOf("Promote", "boost post", "Buy now", "Allow", "While using the app", "Your video deserves more views – try it! Spend €1.")) {
            assertTrue(s, Labels.forbidden(s))
        }
        for (s in listOf("Next", "Discard", "Use", "Add", "OK", "Got it", "Public", "Start Again")) {
            assertFalse(s, Labels.forbidden(s))
        }
        assertFalse(Labels.safe("Publikovať"))
    }

    @Test
    fun titlesAndCaptions() {
        assertEquals("Why cats purr #shorts", Titles.youtube("Why  cats\npurr"))
        assertEquals(100, Titles.youtube("a".repeat(130)).length)
        assertTrue(Titles.captionShown("Why do cats purr at night? #cats", "Why do cats purr at night? #cats #animals"))
        assertFalse(Titles.captionShown("Add description...", "Why do cats purr?"))
        assertFalse(Titles.captionShown(null, "Why"))
    }
}
