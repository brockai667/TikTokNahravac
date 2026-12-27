package sk.brock.nahravac.hudba.logic

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.OffsetDateTime

private fun at(s: String) = OffsetDateTime.parse(s).toInstant().toEpochMilli()

private val NOW = at("2026-12-28T15:40:00+01:00")
private const val TODAY = "2026-12-28"

private fun feedJson(dry: String = "", enabled: Boolean = true) = """
{"version":1,"enabled":$enabled,
 "channels":{"mindblown":{"tiktok":"min.dblowndaily","youtube":"MindBlownDaily",
   "publish":{"tiktok":"phone","youtube":"buffer"}}},
 "videos":[{"id":"mindblown-0001","channel":"mindblown",
   "due":"2026-12-28T15:36:00+01:00","expires":"2026-12-28T23:00:00+01:00",
   "video_clean":"https://example.invalid/clean.mp4","video_full":"https://example.invalid/full.mp4",
   "caption":{"tiktok":"Why do cats purr? #cats","youtube":"Why do cats purr?"},$dry
   "sound":{"tiktok":{"title":"Glass Piano Hall","artist":"Almost June","added_volume":20,"original_volume":null,
     "fallback":[{"title":"Second","artist":"B"},{"title":"Third","artist":"C"},{"title":"Fourth","artist":"D"}]}}}]}
"""

private class FakeHistory(
    val done: Set<String> = emptySet(),
    val last: Long = 0,
    val day: String? = null,
    val tried: Int = 0,
) : History {
    override fun isDone(key: String) = key in done
    override fun tries(key: String) = tried
    override fun lastRunMs() = last
    override fun lastDay(accountKey: String, dry: Boolean) = day
}

class PlanTest {
    private fun next(history: History = FakeHistory(), now: Long = NOW, appDry: Boolean = true, json: String = feedJson()) =
        Planner.next(FeedParser.parse(json), history, now, TODAY, appDry)

    @Test
    fun parsesTheFeed() {
        val feed = FeedParser.parse(feedJson())
        val video = feed.videos.single()
        assertTrue(video.dry)
        val sound = video.sounds.getValue(Net.TIKTOK)
        assertEquals("Glass Piano Hall Almost June", sound.query)
        assertEquals(20, sound.addedVolume)
        assertNull(sound.originalVolume)
        assertNull(sound.startS)
        assertEquals(3, sound.candidates().size)
        assertEquals(setOf(Net.TIKTOK), feed.channels.getValue("mindblown").phone)
    }

    @Test
    fun onlyExplicitFalseTurnsFeedDryOff() {
        assertFalse(FeedParser.parse(feedJson("\"dry\":false,")).videos.single().dry)
        assertTrue(FeedParser.parse(feedJson("\"dry\":\"false\",")).videos.single().dry)
    }

    @Test
    fun brokenVideoIsSkippedAndReported() {
        val problems = ArrayList<String>()
        val feed = FeedParser.parse(
            """{"version":1,"enabled":true,"videos":[{"id":"a/b","channel":"x","due":"2026-12-28T15:36:00+01:00"}]}""",
            problems,
        )
        assertTrue(feed.videos.isEmpty())
        assertEquals(1, problems.size)
    }

    @Test
    fun picksOnlyPhoneNetworks() {
        val job = next()!!
        assertEquals(Net.TIKTOK, job.net)
        assertEquals("min.dblowndaily", job.account)
        assertEquals("mindblown-0001#tiktok#dry", job.key)
        assertNull(next(FakeHistory(done = setOf(job.key))))
    }

    @Test
    fun anyDrySwitchWins() {
        assertTrue(next(appDry = true, json = feedJson("\"dry\":false,"))!!.dry)
        assertTrue(next(appDry = false)!!.dry)
        val live = next(appDry = false, json = feedJson("\"dry\":false,"))!!
        assertFalse(live.dry)
        assertEquals("mindblown-0001#tiktok", live.key)
        assertTrue(Dry.isDry(false, false, true))
        assertFalse(Dry.isDry(false, false, null))
    }

    @Test
    fun respectsTimeHistoryAndSwitch() {
        assertNull(next(now = at("2026-12-28T15:00:00+01:00")))
        assertNull(next(now = at("2026-12-28T23:30:00+01:00")))
        assertNull(next(FakeHistory(last = NOW - 30 * 60_000L)))
        assertNull(next(FakeHistory(day = TODAY)))
        assertNull(next(FakeHistory(tried = 3)))
        assertNull(next(json = feedJson(enabled = false)))
        assertEquals(Net.TIKTOK, next(FakeHistory(last = NOW - 61 * 60_000L, day = "2026-12-27"))?.net)
    }

    @Test
    fun reportLineIsValidJson() {
        val line = Report(
            "a-1", "tiktok", "2026-12-28T15:41:00+01:00", true, "dry_ok", "clean",
            "Glass \"Piano\" Hall", "Glass Piano H…", "verified", "unread", "riadok\ndva", "0.1.0-hudba", 41,
        ).line()
        val o = JSONObject(line)
        assertEquals("dry_ok", o.getString("result"))
        assertEquals("Glass \"Piano\" Hall", o.getString("sound_expected"))
        assertEquals("riadok\ndva", o.getString("reason"))
        assertEquals(41, o.getInt("took_s"))
        assertTrue(line.endsWith("}\n"))
    }
}
