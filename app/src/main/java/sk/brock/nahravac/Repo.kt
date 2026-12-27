package sk.brock.nahravac

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Načítanie kanálov (assets) a stavu fabriky (state.json z GitHubu). Volať mimo hlavného vlákna. */
object Repo {

    /** JSON null / chýbajúce / prázdne -> null (org.json inak vracia text "null"). */
    private fun JSONObject.str(name: String): String? {
        if (isNull(name)) return null
        return optString(name, "").trim().ifEmpty { null }
    }

    fun loadChannels(ctx: Context): List<Channel> {
        val text = ctx.assets.open("channels.json").bufferedReader(Charsets.UTF_8).use { it.readText() }.trim()
        val arr: JSONArray = if (text.startsWith("[")) {
            JSONArray(text)
        } else {
            JSONObject(text).optJSONArray("channels") ?: JSONArray()
        }
        val out = ArrayList<Channel>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.str("stateUrl") ?: continue
            out.add(
                Channel(
                    name = o.str("name") ?: url,
                    tiktok = o.str("tiktok") ?: "",
                    stateUrl = url,
                    account = o.str("account"),
                    format = (o.str("format") ?: FORMAT_STATE).lowercase(Locale.ROOT),
                    dropKey = o.str("dropKey"),
                    suffix = o.str("suffix"),
                    since = o.str("since"),
                    cover = o.str("cover"),
                )
            )
        }
        return out
    }

    /** Formát "state" = state.json fabriky (kľúč `episodes`). Nový formát = nová vetva v [fetchEpisodes] a tu. */
    const val FORMAT_STATE = "state"

    /** Formát "drop" = tiktok_drop.json z repa tiktok-drop (`{repo: {cta, videos: [...]}}`). */
    const val FORMAT_DROP = "drop"

    fun isSupported(channel: Channel): Boolean =
        channel.format == FORMAT_STATE || (channel.format == FORMAT_DROP && channel.dropKey != null)

    /** Najnovšie epizódy (podľa čísla) s videom; formát kanála určuje parser. */
    fun fetchEpisodes(channel: Channel, limit: Int): List<Episode> = when (channel.format) {
        FORMAT_STATE -> fetchStateEpisodes(channel, limit)
        FORMAT_DROP -> fetchDropEpisodes(channel, limit)
        else -> throw IOException("Nepodporovaný formát: ${channel.format}")
    }

    /** ISO čas s posunom (aj „Z“) alebo len dátum (polnoc UTC); inak null. */
    fun instantOf(s: String?): Instant? {
        if (s == null) return null
        return try {
            OffsetDateTime.parse(s).toInstant()
        } catch (e: Exception) {
            try {
                LocalDate.parse(s.take(10)).atStartOfDay(ZoneOffset.UTC).toInstant()
            } catch (e2: Exception) {
                null
            }
        }
    }

    /** False pre diel, ktorého čas vydania (created_at/due) ešte nenastal; diel bez dátumu sa ukáže. */
    fun isReleased(due: String?): Boolean {
        val at = instantOf(due) ?: return true
        return !at.isAfter(Instant.now())
    }

    /** False pre diel starší než [Channel.since]; diel bez dátumu sa ukáže. */
    private fun afterSince(channel: Channel, due: String?): Boolean {
        val since = instantOf(channel.since) ?: return true
        val at = instantOf(due) ?: return true
        return !at.isBefore(since)
    }

    /** Pripojí [Channel.suffix], ak ho text ešte neobsahuje. */
    private fun withSuffix(channel: Channel, text: String): String {
        val s = channel.suffix ?: return text
        if (text.contains(s)) return text
        return if (text.isEmpty()) s else "$text\n\n$s"
    }

    /**
     * Videá jedného repa z tiktok_drop.json, najnovšie (podľa `created_at`/`created`) prvé.
     * Popis = `caption` z fabriky (presne ako pre Buffer); ak chýba, desc (alebo názov) + CTA + hashtagy + [Channel.suffix].
     * id = názov súboru (stabilný kľúč „hotovo“).
     */
    private fun fetchDropEpisodes(channel: Channel, limit: Int): List<Episode> {
        val body = httpGet(channel.stateUrl)
        val repo = JSONObject(body).optJSONObject(channel.dropKey ?: "") ?: return emptyList()
        val videos = repo.optJSONArray("videos") ?: return emptyList()
        val cta = repo.str("cta")
        val brandTags = repo.optJSONArray("brand_hashtags")
        val raw = ArrayList<JSONObject>()
        for (i in 0 until videos.length()) {
            val o = videos.optJSONObject(i) ?: continue
            val url = o.str("url") ?: continue
            if (!url.startsWith("http")) continue
            raw.add(o)
        }
        // Stabilné triedenie: rovnaký dátum ponechá poradie z feedu.
        val sorted = raw.sortedByDescending { it.createdOf() ?: "" }
            .filter { afterSince(channel, it.createdOf()) && isReleased(it.createdOf()) }
        return sorted.take(limit).mapIndexed { i, o ->
            val title = o.str("title") ?: o.str("file") ?: "Video"
            val tags = (o.optJSONArray("hashtags")?.takeIf { it.length() > 0 } ?: brandTags)
                ?.let { arr -> (0 until arr.length()).mapNotNull { arr.optString(it).trim().ifEmpty { null } } }
                ?.joinToString(" ")
                ?.ifEmpty { null }
            val head = o.str("desc") ?: title.replace('-', ' ')
            val text = o.str("caption")
                ?: withSuffix(channel, listOfNotNull(head, cta, tags).joinToString("\n\n"))
            Episode(
                channel = channel,
                number = sorted.size - i,
                id = o.str("file") ?: title,
                title = title,
                text = text,
                videoUrl = o.str("url")!!,
                due = o.createdOf(),
                coverUrl = coverUrlOf(channel, o.str("url")!!, o.str("file")),
                campaignUrl = o.str("campaign_url"),
                captions = o.strMap("captions"),
                titles = o.strMap("titles"),
                platforms = o.optJSONArray("platforms")?.let { arr ->
                    (0 until arr.length()).mapNotNull { arr.optString(it).trim().lowercase(Locale.ROOT).ifEmpty { null } }.toSet()
                } ?: emptySet(),
                ai = o.optBoolean("ai", false),
            )
        }
    }

    /** Podobjekt s textovými hodnotami (kľúče malými písmenami); chýbajúce alebo iné pole = prázdna mapa. */
    private fun JSONObject.strMap(key: String): Map<String, String> {
        val m = optJSONObject(key) ?: return emptyMap()
        val out = HashMap<String, String>()
        for (k in m.keys()) {
            val v = m.optString(k, "").trim()
            if (v.isNotEmpty()) out[k.lowercase(Locale.ROOT)] = v
        }
        return out
    }

    private fun JSONObject.createdOf(): String? = str("created_at") ?: str("created")

    /**
     * Adresa obalu epizódy zo šablóny [Channel.cover]: {video_base} = [videoUrl] bez koncového ".mp4",
     * {slug} = [file] (pri "drop") alebo posledný segment cesty videa, v oboch prípadoch bez ".mp4".
     * Bez šablóny alebo pri videu, ktorého adresa nekončí na ".mp4", vráti null (appka použije snímku z videa).
     */
    private fun coverUrlOf(channel: Channel, videoUrl: String, file: String?): String? {
        val template = channel.cover ?: return null
        if (!videoUrl.endsWith(".mp4", ignoreCase = true)) return null
        val base = videoUrl.dropLast(".mp4".length)
        val name = file ?: base.substringAfterLast('/')
        val slug = if (name.endsWith(".mp4", ignoreCase = true)) name.dropLast(".mp4".length) else name
        return template.replace("{video_base}", base).replace("{slug}", slug)
    }

    /** Epizódy bez `video` alebo s nečíselným kľúčom sa preskočia. */
    private fun fetchStateEpisodes(channel: Channel, limit: Int): List<Episode> {
        val body = httpGet(channel.stateUrl)
        val episodes = JSONObject(body).optJSONObject("episodes") ?: return emptyList()
        val list = ArrayList<Episode>()
        val keys = episodes.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val number = key.toIntOrNull() ?: continue
            val o = episodes.optJSONObject(key) ?: continue
            val video = o.str("video") ?: continue
            if (!video.startsWith("http")) continue
            list.add(
                Episode(
                    channel = channel,
                    number = number,
                    id = o.str("id") ?: key,
                    title = o.str("title") ?: o.str("id") ?: "Epizóda $number",
                    text = withSuffix(channel, o.str("text") ?: ""),
                    videoUrl = video,
                    due = o.str("due"),
                    coverUrl = coverUrlOf(channel, video, null),
                )
            )
        }
        return list.filter { afterSince(channel, it.due) && isReleased(it.due) }.sortedByDescending { it.number }.take(limit)
    }

    /** Kľúč `phone_posts` navrchu feedu ("youtube", "instagram"): na ktoré platformy nahráva diel aj mobil. Chýba = prázdna množina. */
    fun fetchPhonePosts(ctx: Context): Set<String> {
        val out = HashSet<String>()
        val urls = loadChannels(ctx).filter { isSupported(it) && it.format == FORMAT_DROP }.map { it.stateUrl }.distinct()
        for (u in urls) {
            try {
                val arr = JSONObject(httpGet(u)).optJSONArray("phone_posts") ?: continue
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().lowercase(Locale.ROOT).takeIf { it in PhonePosts.PLATFORMS }?.let { out.add(it) }
                }
            } catch (e: Exception) {
                android.util.Log.w("NahravacRunAll", "phone_posts: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        return out
    }

    /** Kľúč `notices` navrchu feedu: pokyny kampaní „Before you submit“, ktoré sme čítali a appka ich smie potvrdiť. */
    fun fetchNotices(ctx: Context): List<String> {
        val urls = loadChannels(ctx).filter { isSupported(it) && it.format == FORMAT_DROP }.map { it.stateUrl }.distinct()
        return urls.flatMap { u ->
            try {
                val arr = JSONObject(httpGet(u)).optJSONArray("notices")
                if (arr == null) emptyList() else (0 until arr.length()).map { arr.optString(it) }
            } catch (e: Exception) {
                android.util.Log.w("NahravacRunAll", "notices: ${e.javaClass.simpleName}: ${e.message}")
                emptyList()
            }
        }
    }

    /** Zoznam `submits` z feedov všetkých "drop" kanálov (kľúč môže chýbať; chyba jedného feedu nezhodí ostatné). */
    fun fetchSubmits(ctx: Context): List<Submit> {
        val out = LinkedHashMap<String, Submit>()
        val urls = loadChannels(ctx).filter { isSupported(it) && it.format == FORMAT_DROP }.map { it.stateUrl }.distinct()
        for (u in urls) {
            try {
                val arr = JSONObject(httpGet(u)).optJSONArray("submits") ?: continue
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.str("id") ?: continue
                    val platform = o.str("platform")?.lowercase(Locale.ROOT) ?: continue
                    val camp = o.str("campaign_url") ?: continue
                    out[id] = Submit(
                        id = id, platform = platform, account = o.str("account") ?: "",
                        caption = o.str("caption") ?: "", title = o.str("title"),
                        dueAt = instantOf(o.str("due")), campaignUrl = camp, ytChannelId = o.str("yt_channel_id"),
                    )
                }
            } catch (e: Exception) {
                android.util.Log.w("NahravacRunAll", "submits: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
        return out.values.toList()
    }

    /** Short nájdený podľa názvu; [source] = kde sa ukázal (do logu). */
    class FoundShort(val url: String, val source: String)

    const val SOURCE_FEED = "RSS"
    private const val SOURCE_PAGE = "stránka kanála"

    /**
     * Odkaz na práve vydaný YouTube Short: názov (po normalizácii medzier) začína prvými 40 znakmi [wanted].
     * Najprv verejný RSS kanál (publikované najviac 45 min dozadu). Ten nové video občas ukáže až po pol hodine, keď ho
     * kampaň už neberie, preto sa hľadá aj na verejnej stránke kanála ([youtubePage]). Tá čas vydania nemá, takže video,
     * ktoré je podľa RSS staršie, sa vynechá. Nenájdené = null. Volať mimo hlavného vlákna.
     */
    fun findYoutubeShort(channelId: String, wanted: String): FoundShort? {
        val ws = Regex("[\\s\\u00A0]+")
        var prefix = wanted.replace(ws, " ").trim().take(40)
        if (prefix.isNotEmpty() && prefix.last().isHighSurrogate()) prefix = prefix.dropLast(1)
        if (prefix.isEmpty()) return null
        val old = HashSet<String>()
        var feedError: Exception? = null
        try {
            val body = httpGet("https://www.youtube.com/feeds/videos.xml?channel_id=" + java.net.URLEncoder.encode(channelId, "UTF-8"))
            val f = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            try {
                f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            } catch (e: Exception) {
            }
            val doc = f.newDocumentBuilder().parse(org.xml.sax.InputSource(java.io.StringReader(body)))
            val entries = doc.getElementsByTagName("entry")
            val now = Instant.now()
            for (i in 0 until entries.length) {
                val e = entries.item(i) as? org.w3c.dom.Element ?: continue
                fun child(tag: String) = e.getElementsByTagName(tag).item(0)?.textContent?.trim()
                val title = child("title")?.replace(ws, " ")?.trim() ?: continue
                val pub = instantOf(child("published")) ?: continue
                val videoId = child("yt:videoId")?.takeIf { Regex("[A-Za-z0-9_-]{6,20}").matches(it) } ?: continue
                if (pub.isBefore(now.minusSeconds(45 * 60L))) {
                    old.add(videoId)
                    continue
                }
                if (title.startsWith(prefix)) return FoundShort("https://www.youtube.com/shorts/$videoId", SOURCE_FEED)
            }
        } catch (e: Exception) {
            feedError = e
        }
        val hit = youtubePage(channelId).firstOrNull { it.first !in old && it.second.replace(ws, " ").trim().startsWith(prefix) }
        if (hit != null) return FoundShort("https://www.youtube.com/shorts/${hit.first}", SOURCE_PAGE)
        feedError?.let { throw it }
        return null
    }

    /** Najnovšie Shorts z verejnej stránky kanála (najnovšie prvé): id a text „názov, počet videní – prehrať…“. Volať mimo hlavného vlákna. */
    fun youtubePage(channelId: String, limit: Int = 3): List<Pair<String, String>> {
        val body = httpGet("https://www.youtube.com/channel/" + java.net.URLEncoder.encode(channelId, "UTF-8") + "/shorts")
        val re = Regex("shorts-shelf-item-([A-Za-z0-9_-]{11})\",\"accessibilityText\":\"((?:[^\"\\\\]|\\\\.)*)\"")
        return re.findAll(body).take(limit).map { m ->
            val text = try {
                JSONObject("{\"d\":\"" + m.groupValues[2] + "\"}").getString("d")
            } catch (e: Exception) {
                m.groupValues[2]
            }
            m.groupValues[1] to text
        }.toList()
    }

    /**
     * Odkaz na TikTok video z verejnej stránky https://www.tiktok.com/embed/@účet: jedno z dvoch najnovších videí,
     * ktorého popis (po normalizácii medzier) začína prvými 40 znakmi [caption]. Nenájdené = null. Volať mimo hlavného vlákna.
     */
    fun findTiktokVideo(account: String, caption: String): String? {
        val acct = account.trim().removePrefix("@")
        if (!Regex("[A-Za-z0-9._]{2,30}").matches(acct)) return null
        val ws = Regex("[\\s\\u00A0]+")
        var prefix = caption.replace(ws, " ").trim().take(40)
        if (prefix.isNotEmpty() && prefix.last().isHighSurrogate()) prefix = prefix.dropLast(1)
        prefix = prefix.substringBefore('@').ifBlank { prefix }       // označený účet TikTok ukazuje jeho menom
        if (prefix.isEmpty()) return null
        val body = httpGet("https://www.tiktok.com/embed/@$acct")
        val re = Regex("\"id\":\"(\\d{15,22})\"[^{}]{0,400}?\"desc\":\"((?:[^\"\\\\]|\\\\.)*)\"")
        val seen = LinkedHashMap<String, String>()
        for (m in re.findAll(body)) {
            val desc = try {
                JSONObject("{\"d\":\"" + m.groupValues[2] + "\"}").getString("d")
            } catch (e: Exception) {
                continue
            }
            if (m.groupValues[1] !in seen) seen[m.groupValues[1]] = desc.replace(ws, " ").trim()
            if (seen.size >= 2) break
        }
        val hit = seen.entries.firstOrNull { it.value.startsWith(prefix) } ?: return null
        return "https://www.tiktok.com/@$acct/video/${hit.key}"
    }

    /** Zapamätaný stav kampane; [until] = dokedy platí (SystemClock.elapsedRealtime). */
    private class CampaignState(val open: Boolean?, val until: Long)

    private val campaignStates = java.util.concurrent.ConcurrentHashMap<String, CampaignState>()

    /** Stav kampane platí 30 min; keď sa stránka nedala prečítať, skúsi sa znova o 10 min (nech výpadok nezdržuje každý beh). */
    private const val CAMPAIGN_TTL_MS = 30 * 60_000L
    private const val CAMPAIGN_RETRY_MS = 10 * 60_000L

    private val CAMPAIGN_URL = Regex("https://contentrewards\\.com/c/campaigns/([0-9a-fA-F-]{36})")
    private val CAMPAIGN_CLOSED = Regex("paused|closed|ended|complete|archived|cancel|expired|not accepting|exhausted")

    /**
     * Berie kampaň Content Rewards klipy? Podľa stavu na jej verejnej stránke: true = áno, false = nie (pozastavená,
     * ukončená…), null = nevedno (iná adresa, neznámy stav, stránka sa nedá prečítať). Volať mimo hlavného vlákna.
     */
    fun campaignOpen(url: String?): Boolean? {
        val id = CAMPAIGN_URL.find(url ?: return null)?.groupValues?.get(1)?.lowercase(Locale.ROOT) ?: return null
        campaignStates[id]?.takeIf { android.os.SystemClock.elapsedRealtime() < it.until }?.let { return it.open }
        var open: Boolean? = null
        var ttl = CAMPAIGN_TTL_MS
        try {
            val status = campaignStatus(id)?.trim()?.lowercase(Locale.ROOT)
            open = when {
                status == null -> null
                status == "accepting clips" || status == "active" -> true
                CAMPAIGN_CLOSED.containsMatchIn(status) -> false
                else -> null
            }
            android.util.Log.i("NahravacRunAll", "kampan ${id.take(8)}: stav ${status ?: "neznámy"} (berie klipy: ${open ?: "nevedno"})")
        } catch (e: Exception) {
            ttl = CAMPAIGN_RETRY_MS
            android.util.Log.w("NahravacRunAll", "kampan ${id.take(8)}: ${e.javaClass.simpleName}: ${e.message}")
        }
        campaignStates[id] = CampaignState(open, android.os.SystemClock.elapsedRealtime() + ttl)
        return open
    }

    /**
     * Text stavu kampane [id]: riadok „- Status: …“ z textovej podoby stránky (adresa + ".md", je tam len táto kampaň),
     * inak prvé pole `status` za jej vlastným `id` v HTML (za ním sú na stránke aj cudzie „Similar live campaigns“).
     */
    private fun campaignStatus(id: String): String? {
        val base = "https://contentrewards.com/c/campaigns/$id"
        val md = try {
            httpGet("$base.md")
        } catch (e: IOException) {
            // Textová podoba nie je (HTTP 404…): skúsi sa HTML. Keď web neodpovedá vôbec, druhý pokus by len čakal.
            if (e.message?.startsWith("HTTP ") != true) throw e
            ""
        }
        Regex("(?m)^- Status: *(.+)$").find(md)?.let { return it.groupValues[1] }
        val html = httpGet(base)
        val own = Regex("\\\\?\"id\\\\?\":\\\\?\"" + Regex.escape(id) + "\\\\?\"").find(html) ?: return null
        return Regex("\\\\?\"status\\\\?\":\\\\?\"(?!success)([a-z_]+)").find(html, own.range.last)?.groupValues?.get(1)
    }

    /** Počty videní najnovších videí z verejného RSS kanála YouTube (najviac 15). Volať mimo hlavného vlákna. */
    fun youtubeViews(channelId: String): List<VideoViews> {
        val body = httpGet("https://www.youtube.com/feeds/videos.xml?channel_id=" + java.net.URLEncoder.encode(channelId, "UTF-8"))
        val idRe = Regex("<yt:videoId>([^<]+)</yt:videoId>")
        val viewsRe = Regex("<media:statistics views=\"(\\d+)\"")
        val titleRe = Regex("<title>([^<]*)</title>")
        return body.split("<entry>").drop(1).mapNotNull { e ->
            val id = idRe.find(e)?.groupValues?.get(1) ?: return@mapNotNull null
            val views = viewsRe.find(e)?.groupValues?.get(1)?.toLongOrNull() ?: return@mapNotNull null
            val title = titleRe.find(e)?.groupValues?.get(1) ?: ""
            VideoViews(id, android.text.Html.fromHtml(title, android.text.Html.FROM_HTML_MODE_LEGACY).toString(), views)
        }
    }

    /** Počty videní najnovších videí z verejnej stránky https://www.tiktok.com/embed/@účet (najviac 10). Volať mimo hlavného vlákna. */
    fun tiktokViews(account: String): List<VideoViews> {
        val acct = account.trim().removePrefix("@")
        if (!Regex("[A-Za-z0-9._]{2,30}").matches(acct)) return emptyList()
        val body = httpGet("https://www.tiktok.com/embed/@$acct")
        val re = Regex("\"id\":\"(\\d{15,22})\",\"desc\":\"((?:[^\"\\\\]|\\\\.)*)\"[^{}]*?\"playCount\":(\\d+)")
        val out = ArrayList<VideoViews>()
        for (m in re.findAll(body)) {
            val views = m.groupValues[3].toLongOrNull() ?: continue
            val desc = try {
                JSONObject("{\"d\":\"" + m.groupValues[2] + "\"}").getString("d")
            } catch (e: Exception) {
                ""
            }
            out.add(VideoViews(m.groupValues[1], desc, views))
        }
        return out.distinctBy { it.id }
    }

    private fun httpGet(url: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.useCaches = false
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("Cache-Control", "no-cache")
            conn.setRequestProperty("User-Agent", "TikTokNahravac/0.2")
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")
            return conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private val shortFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("d.M. HH:mm")

    /** ISO čas (aj len dátum) -> krátky miestny čas "d.M. HH:mm"; nečitateľný = null. */
    fun formatShort(iso: String?): String? {
        val at = instantOf(iso) ?: return null
        return at.atZone(ZoneId.systemDefault()).format(shortFormat)
    }

    private val dueFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("d. M. yyyy HH:mm")

    /** ISO čas (napr. 2026-10-26T18:09:00+00:00) -> miestny čas telefónu. */
    fun formatDue(iso: String?): String? {
        if (iso == null) return null
        return try {
            OffsetDateTime.parse(iso).atZoneSameInstant(ZoneId.systemDefault()).format(dueFormat)
        } catch (e: Exception) {
            iso
        }
    }
}
