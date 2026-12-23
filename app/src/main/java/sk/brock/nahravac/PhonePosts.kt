package sk.brock.nahravac

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

/**
 * Nahratie toho istého dielu z mobilu aj na YouTube (Short) a Instagram (Reel); zapína kľúč `phone_posts` vo feede.
 * Tu je tabuľka cieľov podľa sady (`dropKey`), kľúče „hotovo“ a lokálne odoslania do kampane; samotné klikanie je v [Replayer].
 */
object PhonePosts {
    const val YOUTUBE = "youtube"
    const val INSTAGRAM = "instagram"
    val PLATFORMS = listOf(YOUTUBE, INSTAGRAM)

    /** TikTok nahráva naučený postup, nie je v [PLATFORMS]; tu len na odkaz do kampane a denný strop. */
    const val TIKTOK = "tiktok"

    /** Diely staršie než toto (podľa created_at) sa už nenahrávajú; platený klip (má kampaň) čaká dlhšie. */
    private const val MAX_AGE_MS = 24 * 3_600_000L
    private const val PAID_MAX_AGE_MS = 72 * 3_600_000L

    /** Najviac toľko neplatených klipov jednej sady za deň na platformu; platforma, ktorá tu nie je, strop nemá. */
    private val FREE_PER_DAY = mapOf(YOUTUBE to 1)

    /** Lokálne odoslania staršie než toto sa pri zápise zahodia. */
    private const val LOCAL_KEEP_MS = 3 * 24 * 3_600_000L

    class Target(val ytName: String, val ytChannelId: String, val igUser: String)

    /** Sada (dropKey) -> kanál YouTube a účet Instagramu. */
    private val TARGETS = mapOf(
        "chatdiff" to Target("Chat Diff", "UCFPRMI0Wl_29rOGPZpGPCrw", "chatdiffclips"),
        "clutchdiff" to Target("Clutch Diff", "UCx_9Bxen9v003cx-pqXT8bQ", "clutchdiff"),
    )

    fun target(set: String?): Target? = set?.let { TARGETS[it] }

    fun target(ep: Episode): Target? = target(ep.channel.dropKey)

    /** Kľúč „hotovo“ v [Store]: `<sada>#<súbor>#<platforma>`. */
    fun key(ep: Episode, platform: String): String = "${ep.channel.dropKey}#${ep.id}#$platform"

    fun isFresh(ep: Episode): Boolean {
        val at = Repo.instantOf(ep.due) ?: return false
        val max = if (ep.campaignUrl == null) MAX_AGE_MS else PAID_MAX_AGE_MS
        return Instant.now().toEpochMilli() - at.toEpochMilli() <= max
    }

    /** Neplatený klip, ktorého sada už má na [platform] dnešný strop ([FREE_PER_DAY]); počká na ďalší deň. */
    fun capped(ctx: Context, ep: Episode, platform: String): Boolean {
        val max = FREE_PER_DAY[platform] ?: return false
        return AutoRun.rank(ep) > 0 && Store.freeToday(ctx, "${ep.channel.dropKey}#$platform") >= max
    }

    /** Pripočíta odoslaný neplatený klip k dnešnému počtu sady (pozri [capped]). */
    fun countFree(ctx: Context, ep: Episode, platform: String) {
        if (platform in FREE_PER_DAY && AutoRun.rank(ep) > 0) Store.addFreeToday(ctx, "${ep.channel.dropKey}#$platform")
    }

    /** Platformy z [enabled], na ktoré sa diel ešte má nahrať (cieľ existuje, nie je starý, nie je hotovo, má pokus podľa [AutoRun.hasTries], nie je nad stropom). */
    fun pending(ctx: Context, ep: Episode, enabled: Set<String>): List<String> {
        if (enabled.isEmpty() || target(ep) == null || !isFresh(ep)) return emptyList()
        return PLATFORMS.filter { p ->
            val k = key(ep, p)
            p in enabled && ep.allows(p) && !Store.isPostDone(ctx, k) &&
                AutoRun.hasTries(ep, Store.postTries(ctx, k), Store.postTryAt(ctx, k)) && !capped(ctx, ep, p)
        }
    }

    /** Po odoslaní príspevku založí lokálny „submit“ (rovnaké polia ako položka `submits` vo feede) pre [AutoRun.dueSubmits]; starší záznam toho istého odkazu nahradí. */
    fun addLocalSubmit(ctx: Context, ep: Episode, platform: String) {
        val camp = ep.campaignUrl ?: return
        val t = target(ep) ?: return
        val id = key(ep, platform)
        val now = Instant.now()
        val arr = JSONArray()
        try {
            val old = JSONArray(Store.getLocalSubmits(ctx))
            for (i in 0 until old.length()) {
                val o = old.optJSONObject(i) ?: continue
                if (o.optString("id") == id) continue
                val at = try {
                    Instant.parse(o.optString("due"))
                } catch (e: Exception) {
                    null
                }
                if (at != null && now.toEpochMilli() - at.toEpochMilli() < LOCAL_KEEP_MS) arr.put(o)
            }
        } catch (e: Exception) {
            // poškodený zápis sa zahodí
        }
        val account = when (platform) {
            INSTAGRAM -> t.igUser
            TIKTOK -> ep.channel.tiktok.ifEmpty { ep.channel.name }.trim().removePrefix("@")
            else -> ep.channel.dropKey ?: ep.channel.name
        }
        val o = JSONObject()
            .put("id", id)
            .put("platform", platform)
            .put("account", account)
            .put("caption", if (platform == TIKTOK) ep.text else ep.captionFor(platform))
            .put("title", ep.titleFor(platform))
            .put("due", now.toString())
            .put("campaign_url", camp)
            .put("yt_channel_id", t.ytChannelId)
        arr.put(o)
        Store.setLocalSubmits(ctx, arr.toString())
    }

    fun localSubmits(ctx: Context): List<Submit> {
        val out = ArrayList<Submit>()
        try {
            val arr = JSONArray(Store.getLocalSubmits(ctx))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val due = try {
                    Instant.parse(o.optString("due"))
                } catch (e: Exception) {
                    null
                }
                out.add(
                    Submit(
                        id = o.optString("id"), platform = o.optString("platform"), account = o.optString("account"),
                        caption = o.optString("caption"), title = o.optString("title").ifEmpty { null }, dueAt = due,
                        campaignUrl = o.optString("campaign_url"), ytChannelId = o.optString("yt_channel_id").ifEmpty { null },
                    ),
                )
            }
        } catch (e: Exception) {
            // poškodený zápis = žiadne lokálne odoslania
        }
        return out.filter { it.id.isNotEmpty() && it.campaignUrl.isNotEmpty() }
    }
}
