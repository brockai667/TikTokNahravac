package sk.brock.nahravac.hudba.logic

import org.json.JSONObject
import java.time.Instant

/** Aká iná naša appka je v mobile (podľa versionName balíka sk.brock.nahravac). */
enum class Neighbour { NONE, CLIPPING, MAIN }

/** Kedy sa smie začať: aby sme neskočili do behu inej appky ani do ruky používateľa. */
object Gates {
    const val FROM_MINUTE = 36
    const val TO_MINUTE = 50
    const val QUIET_EVENTS_MS = 3 * 60_000L
    private const val CLIP_BEFORE_MS = 50 * 60_000L
    private const val CLIP_AFTER_MS = 20 * 60_000L
    private const val MIN_BATTERY = 20

    fun neighbour(versionName: String?): Neighbour = when {
        versionName == null -> Neighbour.NONE
        versionName.endsWith("-clip") -> Neighbour.CLIPPING
        else -> Neighbour.MAIN
    }

    fun inMinuteWindow(minute: Int, from: Int = FROM_MINUTE, to: Int = TO_MINUTE): Boolean =
        if (from <= to) minute in from..to else minute >= from || minute <= to

    /** Nočný beh hlavnej appky (4:00): od 3:30 do 5:30 nič. */
    fun inNightBlock(hour: Int, minute: Int): Boolean = (hour * 60 + minute) in (3 * 60 + 30)..(5 * 60 + 30)

    fun batteryOk(percent: Int, charging: Boolean): Boolean = charging || percent >= MIN_BATTERY

    /** Časy z verejného feedu klipov (chatdiff/clutchdiff .videos[].created_at); null = nedá sa prečítať. */
    fun clippingTimes(json: String): List<Long>? = try {
        val root = JSONObject(json)
        val out = ArrayList<Long>()
        var sets = 0
        for (set in listOf("chatdiff", "clutchdiff")) {
            val videos = root.optJSONObject(set)?.optJSONArray("videos") ?: continue
            sets++
            for (i in 0 until videos.length()) {
                val at = videos.optJSONObject(i)?.optString("created_at", "").orEmpty()
                if (at.isNotEmpty()) out.add(Instant.parse(at).toEpochMilli())
            }
        }
        if (sets == 0) null else out
    } catch (e: Exception) {
        null
    }

    /** Žiadny klip nemá termín od 50 minút dozadu do 20 minút dopredu. Nečitateľný feed = nezačínať. */
    fun clippingClear(times: List<Long>?, nowMs: Long): Boolean =
        times != null && times.none { it >= nowMs - CLIP_BEFORE_MS && it <= nowMs + CLIP_AFTER_MS }

    /**
     * V popredí je domovská obrazovka, Brock Terminal alebo my, a aspoň 3 minúty neprišla udalosť z TikToku,
     * YouTube, Instagramu ani Chrome ([quietMs] = null, keď ešte žiadna neprišla).
     */
    fun frontClear(front: String?, allowed: Set<String>, quietMs: Long?): Boolean =
        front != null && front in allowed && (quietMs == null || quietMs >= QUIET_EVENTS_MS)
}
