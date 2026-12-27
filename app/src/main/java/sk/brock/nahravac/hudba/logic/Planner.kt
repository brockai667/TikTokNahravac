package sk.brock.nahravac.hudba.logic

/** Jedna úloha: jedno video na jednu sieť. */
data class Job(val video: Video, val net: Net, val account: String, val dry: Boolean) {
    /** Kľúč proti dvojitému odoslaniu; skúšky majú vlastný, aby nezabránili neskoršiemu ostrému odoslaniu. */
    val key: String get() = key(video.id, net, dry)
    val accountKey: String get() = net.key + ":" + account.lowercase()

    companion object {
        fun key(id: String, net: Net, dry: Boolean): String = id + "#" + net.key + (if (dry) "#dry" else "")
    }
}

/** Čo si mobil pamätá. */
interface History {
    fun isDone(key: String): Boolean
    fun tries(key: String): Int
    /** Čas posledného behu akejkoľvek úlohy (ms), 0 = nikdy. */
    fun lastRunMs(): Long
    /** Deň (yyyy-MM-dd) posledného ostrého, resp. skúšobného odoslania na účet. */
    fun lastDay(accountKey: String, dry: Boolean): String?
}

object Dry {
    /** Stačí jeden z troch vypínačov; chýbajúci údaj vo feede sa počíta ako skúška (rieši parser). */
    fun isDry(appDry: Boolean, feedDry: Boolean, commandDry: Boolean?): Boolean = appDry || feedDry || commandDry == true
}

object Planner {
    const val MIN_GAP_MS = 60 * 60_000L
    const val MAX_TRIES = 3

    /**
     * Ďalšia úloha, alebo null. [today] = miestny dátum yyyy-MM-dd. Poradie: najstarší termín, potom TikTok,
     * Instagram, YouTube. Do [why] sa zapíše, prečo ostatné nejdú.
     */
    fun next(feed: Feed, history: History, nowMs: Long, today: String, appDry: Boolean, why: MutableList<String> = ArrayList()): Job? {
        if (!feed.enabled) {
            why.add("feed je vypnutý (enabled: false)")
            return null
        }
        val last = history.lastRunMs()
        if (last > 0 && nowMs - last in 0 until MIN_GAP_MS) {
            why.add("od posledného behu neprešlo 60 minút")
            return null
        }
        for (job in jobs(feed, nowMs, appDry, why)) {
            val reason = when {
                history.isDone(job.key) -> "už hotové"
                history.tries(job.key) >= MAX_TRIES -> "pokusy vyčerpané"
                history.lastDay(job.accountKey, job.dry) == today -> "účet už dnes mal video"
                else -> null
            }
            if (reason == null) return job
            why.add("${job.key}: $reason")
        }
        return null
    }

    /** Všetky úlohy tohto mobilu, ktorých okno práve beží (bez ohľadu na históriu). */
    fun jobs(feed: Feed, nowMs: Long, appDry: Boolean, why: MutableList<String> = ArrayList()): List<Job> {
        val out = ArrayList<Job>()
        for (v in feed.videos.sortedWith(compareBy<Video>({ it.dueMs }, { it.id }))) {
            if (nowMs < v.dueMs || nowMs >= v.expiresMs) continue
            val ch = feed.channels[v.channel]
            if (ch == null) {
                why.add("${v.id}: neznámy kanál ${v.channel}")
                continue
            }
            for (net in Net.values()) {
                if (net !in ch.phone) continue
                val problem = problem(ch, v, net)
                if (problem != null) {
                    why.add("${v.id} ${net.key}: $problem")
                    continue
                }
                out.add(Job(v, net, ch.accounts.getValue(net), Dry.isDry(appDry, v.dry, null)))
            }
        }
        return out
    }

    /** Prečo video na sieť nemôže ísť vôbec, alebo null. */
    fun problem(ch: ChannelCfg, v: Video, net: Net): String? = when {
        ch.accounts[net].isNullOrBlank() -> "kanál nemá účet"
        v.captions[net].isNullOrBlank() -> "prázdny popis"
        v.videoClean == null && v.videoFull == null -> "chýba video"
        v.videoFull == null && v.sounds[net] == null -> "bez zvuku chýba video_full"
        else -> null
    }
}
