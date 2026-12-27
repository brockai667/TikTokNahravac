package sk.brock.nahravac.hudba.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

private const val H = 2408
private val NONE = Labels.TIKTOK.none
private val SPEC = SoundSpec(query = "q", title = "Glass Piano Hall", artist = "Almost June")

/** Časť editora TikToku tak, ako ju vrátil mobil A14 24. 12. 2026. */
private fun editor(chip: String, id: String?) = listOf(
    ScreenText(null, "Music", "com.zhiliaoapp.musically:id/fm1", Box(395, 234, 440, 279)),
    ScreenText(chip, null, id, Box(440, 198, 707, 322)),
    ScreenText("Your Story", null, "com.zhiliaoapp.musically:id/tv_quick_publish", Box(223, 2157, 448, 2213)),
    ScreenText("Next", null, "com.zhiliaoapp.musically:id/rg_", Box(747, 2158, 849, 2214)),
    ScreenText(null, "Voice", null, Box(922, 1252, 1080, 1398)),
)

class ChipTest {
    private fun state(chip: String?) = Chip.classify(chip, SPEC, NONE)

    @Test
    fun findsChipById() {
        val found = Chip.find(editor("Add sound", "com.zhiliaoapp.musically:id/tv_top_text"), H, "tv_top_text", NONE)
        assertEquals("Add sound", found?.label)
    }

    @Test
    fun findsRenamedChipNextToTheIcon() {
        assertEquals("Glass Piano Hall", Chip.find(editor("Glass Piano Hall", null), H, "tv_top_text", NONE)?.label)
    }

    @Test
    fun noChipOnOtherScreen() {
        assertNull(Chip.find(listOf(ScreenText("Post", null, null, Box(600, 2200, 900, 2300))), H, "tv_top_text", NONE))
    }

    @Test
    fun classifiesChipTexts() {
        assertEquals(SoundState.NONE, state("Add sound"))
        assertEquals(SoundState.VERIFIED, state("Glass Piano Hall"))
        assertEquals(SoundState.VERIFIED, state("Glass Piano Hall - Almost June"))
        assertEquals(SoundState.VERIFIED, state("Glass Piano H…"))
        assertEquals(SoundState.OTHER, state("Glass Pia…"))
        assertEquals(SoundState.OTHER, state("Glass Piano Hall (sped up)"))
        assertEquals(SoundState.OTHER, state("original sound - clutchdiff"))
        assertEquals(SoundState.UNREADABLE, state(null))
        assertEquals(SoundState.UNREADABLE, state("  "))
    }

    @Test
    fun withoutExpectedSoundEverythingElseIsForeign() {
        assertEquals(SoundState.OTHER, Chip.classify("Glass Piano Hall", null, NONE))
        assertEquals(SoundState.NONE, Chip.classify("add sound", null, NONE))
    }
}
