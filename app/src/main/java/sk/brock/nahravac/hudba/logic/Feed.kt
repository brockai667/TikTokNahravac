package sk.brock.nahravac.hudba.logic

import org.json.JSONArray
import org.json.JSONObject
import java.time.OffsetDateTime

enum class Net(val key: String) {
    TIKTOK("tiktok"), INSTAGRAM("instagram"), YOUTUBE("youtube");

    companion object {
        fun of(s: String?): Net? = values().firstOrNull { it.key.equals(s?.trim(), ignoreCase = true) }
    }
}

data class ChannelCfg(
    val key: String,
    /** Účet na sieti: TikTok handle, meno kanála YouTube, používateľ Instagramu. */
    val accounts: Map<Net, String>,
    /** Siete, ktoré má posielať tento mobil (v „publish“ je hodnota „phone“). */
    val phone: Set<Net>,
)

data class Video(
    val id: String,
    val channel: String,
    val dueMs: Long,
    val expiresMs: Long,
    val videoClean: String?,
    val videoFull: String?,
    val shaClean: String?,
    val shaFull: String?,
    val captions: Map<Net, String>,
    val titles: Map<Net, String>,
    /** true, pokiaľ feed výslovne nepovie "dry": false. */
    val dry: Boolean,
    val sounds: Map<Net, SoundSpec>,
)

data class Feed(
    val enabled: Boolean,
    val channels: Map<String, ChannelCfg>,
    val videos: List<Video>,
    /** labels.<sieť>.<zoznam> = [texty] */
    val labels: Map<Net, Map<String, List<String>>>,
)

/** Čítanie feedu. Chybný záznam sa vynechá a zapíše do [problems]; chybný celý súbor hodí výnimku. */
object FeedParser {
    private const val DEFAULT_LIFE_MS = 12 * 3_600_000L
    private val SAFE_ID = Regex("^[A-Za-z0-9._-]{1,80}$")

    fun parse(json: String, problems: MutableList<String> = ArrayList()): Feed {
        val root = JSONObject(json)
        val version = root.optInt("version", 0)
        require(version == 1) { "neznáma verzia feedu: $version" }

        val channels = LinkedHashMap<String, ChannelCfg>()
        root.optJSONObject("channels")?.let { all ->
            for (key in keys(all)) {
                val c = all.optJSONObject(key) ?: continue
                val accounts = HashMap<Net, String>()
                val phone = HashSet<Net>()
                val publish = c.optJSONObject("publish")
                for (net in Net.values()) {
                    str(c, net.key)?.let { accounts[net] = it }
                    if (publish != null && str(publish, net.key) == "phone") phone.add(net)
                }
                channels[key] = ChannelCfg(key, accounts, phone)
            }
        }

        val videos = ArrayList<Video>()
        val seen = HashSet<String>()
        val list = root.optJSONArray("videos") ?: JSONArray()
        for (i in 0 until list.length()) {
            val v = list.optJSONObject(i) ?: continue
            try {
                val video = video(v)
                if (!seen.add(video.id)) problems.add("dvakrát id ${video.id}") else videos.add(video)
            } catch (e: Exception) {
                problems.add("video č. $i: ${e.message}")
            }
        }

        val labels = HashMap<Net, Map<String, List<String>>>()
        root.optJSONObject("labels")?.let { all ->
            for (net in Net.values()) {
                val o = all.optJSONObject(net.key) ?: continue
                labels[net] = keys(o).associateWith { strings(o.optJSONArray(it)) }
            }
        }
        return Feed(root.optBoolean("enabled", false), channels, videos, labels)
    }

    private fun video(v: JSONObject): Video {
        val id = str(v, "id") ?: throw IllegalArgumentException("chýba id")
        require(SAFE_ID.matches(id)) { "zlé id: $id" }
        val channel = str(v, "channel") ?: throw IllegalArgumentException("$id: chýba channel")
        val due = time(str(v, "due") ?: throw IllegalArgumentException("$id: chýba due"))
        val expires = str(v, "expires")?.let { time(it) } ?: (due + DEFAULT_LIFE_MS)
        val dry = v.opt("dry") != false

        val captions = HashMap<Net, String>()
        val titles = HashMap<Net, String>()
        val sounds = HashMap<Net, SoundSpec>()
        val cap = v.optJSONObject("caption")
        val tit = v.optJSONObject("title")
        val snd = v.optJSONObject("sound")
        for (net in Net.values()) {
            cap?.let { str(it, net.key) }?.let { captions[net] = it }
            tit?.let { str(it, net.key) }?.let { titles[net] = it }
            snd?.optJSONObject(net.key)?.let { o -> sound(o, true)?.let { sounds[net] = it } }
        }
        return Video(
            id, channel, due, expires,
            https(str(v, "video_clean")), https(str(v, "video_full")),
            str(v, "sha256_clean"), str(v, "sha256_full"),
            captions, titles, dry, sounds,
        )
    }

    private fun sound(o: JSONObject, withFallback: Boolean): SoundSpec? {
        val title = str(o, "title") ?: return null
        val artist = str(o, "artist") ?: return null
        val fallback = ArrayList<SoundSpec>()
        if (withFallback) {
            val a = o.optJSONArray("fallback")
            if (a != null) {
                for (i in 0 until a.length()) a.optJSONObject(i)?.let { f -> sound(f, false)?.let { fallback.add(it) } }
            }
        }
        return SoundSpec(
            query = str(o, "query") ?: "$title $artist",
            title = title,
            titleAliases = strings(o.optJSONArray("title_aliases")),
            artist = artist,
            artistAliases = strings(o.optJSONArray("artist_aliases")),
            startS = if (o.isNull("start_s")) null else o.optDouble("start_s").takeIf { !it.isNaN() },
            addedVolume = volume(o, "added_volume"),
            originalVolume = volume(o, "original_volume"),
            required = o.optBoolean("required", false),
            fallback = fallback,
        )
    }

    private fun volume(o: JSONObject, key: String): Int? =
        if (o.isNull(key)) null else o.optInt(key, -1).takeIf { it in 0..200 }

    private fun time(s: String): Long = OffsetDateTime.parse(s).toInstant().toEpochMilli()

    private fun https(s: String?): String? = s?.takeIf { it.startsWith("https://") }

    private fun str(o: JSONObject, key: String): String? =
        if (o.isNull(key)) null else (o.opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

    private fun strings(a: JSONArray?): List<String> {
        if (a == null) return emptyList()
        return (0 until a.length()).mapNotNull { (a.opt(it) as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
    }

    private fun keys(o: JSONObject): List<String> {
        val out = ArrayList<String>()
        val it = o.keys()
        while (it.hasNext()) out.add(it.next().toString())
        return out
    }
}
