package sk.brock.nahravac

import android.app.KeyguardManager
import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** Samočinné nahrávanie: spoločná logika výberu dielov pre [RunAllReceiver] aj päťminútový časovač služby dostupnosti. */
object AutoRun {
    private const val TAG = RunAllReceiver.TAG

    /** Najviac toľko samočinných spustení jedného neplateného dielu; potom ho samočinný režim vynechá (ručný beh ide ďalej). */
    const val MAX_TRIES = 3

    /** Platený diel (jeho kampaň berie klipy): viac pokusov, ale s rozostupom, aby dočasná chyba neminula všetky naraz. */
    private const val PAID_TRIES = 8
    private const val PAID_GAP_MS = 45 * 60_000L

    private val checking = AtomicBoolean(false)

    @Volatile
    private var lastState = ""

    /** Posledný dôvod preskočenia zapísaný do posted.jsonl; rovnaký sa nezapisuje znova (pozri [recordSkip]). */
    @Volatile
    private var lastSkip = ""

    /** Počty videní sa skúsia najskôr v tomto čase (SystemClock.elapsedRealtime), nie pri každej kontrole (pozri [recordViews]). */
    @Volatile
    private var viewsAfter = 0L

    /** Koľko dielov kanála sa načíta na výber (diely z budúcnosti sa už pri načítaní vynechajú). */
    const val FETCH_LIMIT = 30

    /**
     * Poradie dielu: 0 = platený (kampaň berie klipy alebo sa jej stav nedá zistiť), 1 = neplatený, 2 = jeho kampaň
     * je zavretá. Môže čítať stránku kampane ([Repo.campaignOpen]), preto mimo hlavného vlákna.
     */
    fun rank(ep: Episode): Int = when {
        ep.campaignUrl == null -> 1
        Repo.campaignOpen(ep.campaignUrl) == false -> 2
        else -> 0
    }

    /** Smie sa diel skúsiť teraz? [tries] = počet doterajších pokusov, [lastAt] = čas posledného (ms; 0 = neznámy). */
    fun hasTries(ep: Episode, tries: Int, lastAt: Long): Boolean =
        if (rank(ep) == 0) tries < PAID_TRIES && System.currentTimeMillis() - lastAt >= PAID_GAP_MS else tries < MAX_TRIES

    /** Vydané diely kanála, ktoré ešte platia ([PhonePosts.isFresh]): najprv platené, potom ostatné (pozri [rank]), každé od najstaršieho. */
    private fun candidates(ch: Channel): List<Episode> =
        Repo.fetchEpisodes(ch, FETCH_LIMIT).filter { PhonePosts.isFresh(it) }.sortedBy { Repo.instantOf(it.due) }
            .groupBy { rank(it) }.toSortedMap().values.flatten()

    /**
     * Čistý výber jedného dielu sady: [inOrder] sú vydané diely v poradí, v akom majú ísť; prvý diel, ktorý ešte treba
     * (nie je hotový na TikToku a má ešte pokusy, alebo je hotový a čakajú naň YouTube/Instagram), vyhrá.
     * Vráti dvojicu (diel, len mobil) alebo null.
     */
    fun <T> pickNext(inOrder: List<T>, isDone: (T) -> Boolean, hasTriesLeft: (T) -> Boolean, phonePending: (T) -> Boolean): Pair<T, Boolean>? {
        for (e in inOrder) {
            if (isDone(e)) {
                if (phonePending(e)) return e to true
            } else if (hasTriesLeft(e)) {
                return e to false
            }
        }
        return null
    }

    /**
     * Prvý nehotový diel každého kanála v poradí [candidates], jeden na kanál a beh; kanál s plateným dielom ide prvý.
     * Pri [auto] sa vynechajú diely, ktoré už nemajú samočinný pokus (pozri [hasTries]).
     */
    fun collect(app: Context, auto: Boolean): List<Replayer.Item> {
        val items = ArrayList<Replayer.Item>()
        // Kľúč phone_posts: diel, ktorý je už na TikToku, sa donahrá na chýbajúce platformy (YouTube/Instagram).
        val phone = try {
            Repo.fetchPhonePosts(app)
        } catch (e: Exception) {
            emptySet()
        }
        for (ch in Repo.loadChannels(app)) {
            if (!Repo.isSupported(ch)) continue
            try {
                val pick = pickNext(
                    candidates(ch),
                    // klip len pre YouTube/Instagram sa na TikTok nedáva, neplatený nad denným stropom dnes tiež nie
                    isDone = { Store.isDone(app, it.key) || !it.allows(PhonePosts.TIKTOK) || PhonePosts.capped(app, it, PhonePosts.TIKTOK) },
                    hasTriesLeft = { !auto || hasTries(it, Store.autoTries(app, it.key), Store.autoTryAt(app, it.key)) },
                    phonePending = { PhonePosts.pending(app, it, phone).isNotEmpty() },
                ) ?: continue
                items.add(Replayer.Item(pick.first, pick.first.text, phoneOnly = pick.second))
            } catch (e: Exception) {
                Log.w(TAG, "kanal ${ch.name}: ${e.message}")
            }
        }
        return items.sortedBy { rank(it.episode) }
    }

    /**
     * Jedna samočinná kontrola (časovač: [source] = "timer", shell: "shell"). Beží na vlastnom vlákne.
     * Najprv odkazy do kampaní (Content Rewards berie len príspevky z posledných 30 min), nahrávanie až keď žiadny nečaká.
     */
    fun check(context: Context, source: String) {
        val app = context.applicationContext
        val verbose = source != "timer"
        fun note(state: String, warn: Boolean = false) {
            if (verbose || state != lastState) {
                if (warn) Log.w(TAG, "auto: $state") else Log.i(TAG, "auto: $state")
            }
            lastState = state
        }
        val reason = skipReason(app)
        if (reason != null) {
            note("preskocene – $reason")
            recordSkip(app, reason)
            return
        }
        if (!checking.compareAndSet(false, true)) {
            note("preskocene – kontrola uz bezi")
            return
        }
        Thread {
            try {
                val subs = dueSubmits(app)
                val items = if (subs.isEmpty()) collect(app, true) else emptyList()
                val svc = TikTokAccessibilityService.instance
                if (subs.isEmpty() && items.isEmpty()) {
                    lastSkip = ""
                    note("ziadny novy diel")
                    recordViews(app)
                } else if (!wakeScreen(app)) {
                    note("preskocene – $DARK")
                    recordSkip(app, DARK)
                } else if (subs.isNotEmpty() && svc?.runSubmits(subs) == true) {
                    lastSkip = ""
                    Log.i(TAG, "auto: kampane (${subs.size})")
                    lastState = "kampane"
                } else if (items.isNotEmpty() && svc?.runAll(items) == true) {
                    lastSkip = ""
                    for (item in items) if (!item.phoneOnly) Store.addAutoTry(app, item.episode.key)
                    Log.i(TAG, "auto: spustene (${items.size})")
                    lastState = "spustene"
                } else {
                    note("preskocene – sluzba je zaneprazdnena")
                }
            } catch (e: Exception) {
                Log.w(TAG, "auto: zlyhalo: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                checking.set(false)
            }
        }.start()
    }

    private const val BUSY = "uz nieco bezi"
    private const val DARK = "obrazovka sa nerozsvietila"

    /** Zapíše dôvod preskočenej kontroly do posted.jsonl, len keď sa zmenil (kontrola je každých 5 min); vlastný beh sa nezapisuje. */
    private fun recordSkip(app: Context, reason: String) {
        if (reason == BUSY || reason == lastSkip) return
        lastSkip = reason
        Thread { Diag.appendSkipped(app, reason) }.start()
    }

    /**
     * Raz denne zapíše počty videní našich videí z verejných stránok (YouTube RSS, TikTok embed) do views.jsonl.
     * Len keď niet čo robiť; čo sa nepodarilo prečítať, skúsi sa najskôr o hodinu.
     */
    private fun recordViews(app: Context) {
        val now = SystemClock.elapsedRealtime()
        if (now < viewsAfter) return
        viewsAfter = now + 3_600_000L
        for (ch in Repo.loadChannels(app)) {
            val t = PhonePosts.target(ch.dropKey) ?: continue
            for (platform in listOf(PhonePosts.YOUTUBE, PhonePosts.TIKTOK)) {
                val key = "${ch.dropKey}#$platform"
                if (Store.isViewsDone(app, key)) continue
                try {
                    val videos = if (platform == PhonePosts.YOUTUBE) Repo.youtubeViews(t.ytChannelId) else Repo.tiktokViews(ch.tiktok)
                    if (videos.isNotEmpty()) {
                        Diag.appendViews(app, platform, ch.slug, videos)
                        Store.setViewsDone(app, key)
                    }
                    Log.i(TAG, "videnia $key: ${videos.size} videi")
                } catch (e: Exception) {
                    Log.w(TAG, "videnia $key: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }
    }

    /** Najviac toľko pokusov na odoslanie jedného príspevku do kampane. */
    const val MAX_SUBMIT_TRIES = 6

    private const val CLOSED = "kampaň neberie klipy, odkaz sa neposiela"

    /** Odkaz [id] do zavretej kampane sa neposiela: dôvod ide do submitted.jsonl, pre jeden odkaz len raz. */
    fun noteClosed(app: Context, id: String, account: String, campaignUrl: String, platform: String) {
        if (Store.isSubmitClosed(app, id)) return
        Store.setSubmitClosed(app, id)
        Log.i(TAG, "kampan: $id: $CLOSED")
        Diag.appendSubmitted(app, id, account, campaignUrl, false, CLOSED, false, id, platform)
    }

    /** Príspevky na odoslanie z feedu aj lokálne ([PhonePosts.localSubmits]), každé id raz. */
    private fun allSubmits(app: Context): List<Submit> {
        val feed = Repo.fetchSubmits(app)
        val ids = feed.map { it.id }.toSet()
        return feed + PhonePosts.localSubmits(app).filter { it.id !in ids }
    }

    /**
     * Nehotové príspevky s < [MAX_SUBMIT_TRIES] pokusmi, ktorých okno (due + 2 min až due + 28 min) práve beží, podľa due.
     * Príspevok do zavretej kampane sa vynechá ([record] = dôvod sa zapíše, pozri [noteClosed]). Volať mimo hlavného vlákna.
     */
    fun dueSubmits(app: Context, record: Boolean = true): List<Submit> {
        val now = java.time.Instant.now()
        return allSubmits(app).filter { s ->
            val due = s.dueAt ?: return@filter false
            !Store.isSubmitDone(app, s.id) && Store.submitTries(app, s.id) < MAX_SUBMIT_TRIES &&
                !now.isBefore(due.plusSeconds(2 * 60L)) && !now.isAfter(due.plusSeconds(28 * 60L))
        }.filter { s ->
            val closed = Repo.campaignOpen(s.campaignUrl) == false
            if (closed && record) noteClosed(app, s.id, s.account, s.campaignUrl, s.platform)
            !closed
        }.sortedBy { it.dueAt }
    }

    /**
     * Výpis plánu do logu (adb PLAN): odkazy a diely v poradí, v akom by teraz išli, a dôvody pri ostatných.
     * Nič nenahráva, neodosiela, nerozsvieti obrazovku ani nič nezapisuje.
     */
    fun plan(context: Context) {
        val app = context.applicationContext
        fun log(line: String) = Log.i(TAG, "plan: $line")
        Thread {
            try {
                val skip = skipReason(app)
                log(if (skip == null) "kontrola by teraz bežala" else "kontrola by sa teraz preskočila – $skip")
                val subs = dueSubmits(app, record = false)
                log("odkazy na odoslanie teraz: ${subs.size}")
                for ((i, s) in subs.withIndex()) log("odkaz ${i + 1}. ${s.id} – ${submitState(app, s)}")
                val since = java.time.Instant.now().minusSeconds(28 * 60L)
                for (s in allSubmits(app)) {
                    if (subs.any { it.id == s.id } || s.dueAt?.isAfter(since) != true) continue
                    log("odkaz teraz nejde: ${s.id} – ${submitState(app, s)}")
                }
                val phone = Repo.fetchPhonePosts(app)
                for (ch in Repo.loadChannels(app)) {
                    if (!Repo.isSupported(ch)) continue
                    for (ep in candidates(ch)) {
                        val hours = (System.currentTimeMillis() - (Repo.instantOf(ep.due)?.toEpochMilli() ?: 0L)) / 3_600_000L
                        log("diel ${ep.key} ($hours h, ${paidState(ep)}) – " + PLAN_PLATFORMS.joinToString(", ") { "$it: ${postState(app, ep, it, phone)}" })
                    }
                }
                val items = collect(app, true)
                log("nahrávanie v tomto poradí: ${items.size}" + if (subs.isEmpty()) "" else " (až keď žiadny odkaz nečaká)")
                for ((i, item) in items.withIndex()) {
                    val ep = item.episode
                    val platforms = PhonePosts.pending(app, ep, phone).let { if (item.phoneOnly) it else listOf(PhonePosts.TIKTOK) + it }
                    log("nahrať ${i + 1}. ${ep.key} (${paidState(ep)}) – ${platforms.joinToString(", ")}")
                }
                log("koniec")
            } catch (e: Exception) {
                Log.w(TAG, "plan: zlyhalo: ${e.javaClass.simpleName}: ${e.message}")
            }
        }.start()
    }

    private val PLAN_PLATFORMS = listOf(PhonePosts.TIKTOK, PhonePosts.YOUTUBE, PhonePosts.INSTAGRAM)

    private fun paidState(ep: Episode): String = if (ep.campaignUrl == null) "neplatený" else "platený, ${campaignText(ep.campaignUrl)}"

    private fun campaignText(url: String): String = when (Repo.campaignOpen(url)) {
        true -> "kampaň otvorená"
        false -> "kampaň zavretá"
        null -> "stav kampane nevedno"
    }

    private fun submitState(app: Context, s: Submit): String {
        val tries = Store.submitTries(app, s.id)
        val min = s.dueAt?.let { java.time.Duration.between(it, java.time.Instant.now()).toMinutes() }
        val done = if (Store.isSubmitDone(app, s.id)) ", už odoslaný" else ""
        return "platený, ${campaignText(s.campaignUrl)}, $min min od vydania, pokusy $tries/$MAX_SUBMIT_TRIES$done"
    }

    /** Stav dielu na jednej platforme pre [plan]. */
    private fun postState(app: Context, ep: Episode, platform: String, phone: Set<String>): String {
        val tiktok = platform == PhonePosts.TIKTOK
        val key = if (tiktok) ep.key else PhonePosts.key(ep, platform)
        val done = if (tiktok) Store.isDone(app, key) else Store.isPostDone(app, key)
        val tries = if (tiktok) Store.autoTries(app, key) else Store.postTries(app, key)
        val lastAt = if (tiktok) Store.autoTryAt(app, key) else Store.postTryAt(app, key)
        val max = if (rank(ep) == 0) PAID_TRIES else MAX_TRIES
        return when {
            done -> "hotové"
            !ep.allows(platform) -> "nejde tam"
            !tiktok && (platform !in phone || PhonePosts.target(ep) == null) -> "vypnuté"
            PhonePosts.capped(app, ep, platform) -> "denný strop neplatených"
            tries >= max -> "pokusy vyčerpané $tries/$max"
            !hasTries(ep, tries, lastAt) -> "čaká na rozostup, pokusy $tries/$max"
            else -> "treba, pokusy $tries/$max"
        }
    }

    /** Okamžitá kontrola len príspevkov na odoslanie do kampane (adb SUBMITS_CHECK, na testovanie). */
    fun checkSubmits(context: Context) {
        val app = context.applicationContext
        val reason = skipReason(app)
        if (reason != null) {
            Log.i(TAG, "auto: kampane preskocene – $reason")
            return
        }
        Thread {
            try {
                if (!wakeScreen(app)) {
                    Log.w(TAG, "auto: kampane preskocene – obrazovka sa nerozsvietila")
                    return@Thread
                }
                val subs = dueSubmits(app)
                if (subs.isEmpty()) {
                    Log.i(TAG, "auto: kampane (0)")
                } else if (TikTokAccessibilityService.instance?.runSubmits(subs) == true) {
                    Log.i(TAG, "auto: kampane (${subs.size})")
                } else {
                    Log.w(TAG, "auto: kampane preskocene – sluzba je zaneprazdnena")
                }
            } catch (e: Exception) {
                Log.w(TAG, "auto: kampane zlyhalo: ${e.javaClass.simpleName}: ${e.message}")
            }
        }.start()
    }

    /** Dôvod, prečo sa kontrola preskočí, alebo null. */
    private fun skipReason(app: Context): String? {
        if (!Store.isAutoRun(app)) return "vypnute"
        val svc = TikTokAccessibilityService.instance ?: return "sluzba dostupnosti nie je zapnuta"
        if (svc.isBusy()) return BUSY
        if (TikTokShare.installedPackage(app) == null) return "TikTok nie je nainstalovany"
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        // Zhasnutá obrazovka nevadí: keď je čo nahrať, rozsvieti ju [wakeScreen]. Zámok appka nikdy neodomyká.
        if (pm.isInteractive && keyguard(app).isKeyguardLocked) return "telefon je zamknuty"
        if (!pm.isInteractive) {
            if (keyguard(app).isDeviceSecure) return "obrazovka je vypnuta a telefon ma zamok"
            val bm = app.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            if (!bm.isCharging && bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) < MIN_BATTERY) return "slaba bateria"
        }
        return null
    }

    private fun keyguard(app: Context) = app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

    /** Mimo nabíjačky sa pod toľkými percentami obrazovka nerozsvecuje. */
    private const val MIN_BATTERY = 15

    /** Obrazovka ostane svietiť najviac takto dlho (zámok sa pustí skôr, keď beh skončí). */
    private const val WAKE_MAX_MS = 40 * 60_000L

    /**
     * Rozsvieti zhasnutú obrazovku a drží ju, kým beží nahrávanie (mobil mimo nabíjačky zhasne po dvoch minútach).
     * Nič neodomyká: ak sa ukáže zámok, vráti false. Volať mimo hlavného vlákna.
     */
    @Volatile
    private var wakeLock: PowerManager.WakeLock? = null

    @Suppress("DEPRECATION")
    private fun acquireWake(app: Context): PowerManager.WakeLock {
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "nahravac:beh",
        )
        lock.setReferenceCounted(false)
        lock.acquire(WAKE_MAX_MS)
        return lock
    }

    /**
     * Počas behu: keď obrazovka medzitým zhasla (mobil mimo nabíjačky), rozsvieti ju znova. Nič neodomyká.
     * True = obrazovka svieti a nie je zamknutá. Volať mimo hlavného vlákna.
     */
    fun ensureScreenOn(context: Context): Boolean {
        val app = context.applicationContext
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isInteractive) return !keyguard(app).isKeyguardLocked
        val old = wakeLock
        val lock = acquireWake(app)
        wakeLock = lock
        try {
            if (old != null && old.isHeld) old.release()
        } catch (e: Exception) {
        }
        var waited = 0
        while (!pm.isInteractive && waited < 5_000) {
            Thread.sleep(250)
            waited += 250
        }
        Thread.sleep(1_500)
        val ok = pm.isInteractive && !keyguard(app).isKeyguardLocked
        Log.i(TAG, if (ok) "auto: obrazovka znova rozsvietena" else "auto: obrazovka sa znova nerozsvietila")
        watchWake(lock)
        return ok
    }

    /** Pustí zámok obrazovky, až keď beh naozaj skončil (tri kontroly po sebe bez behu). */
    private fun watchWake(lock: PowerManager.WakeLock) {
        Thread {
            Thread.sleep(15_000)
            var idle = 0
            while (lock.isHeld && idle < 3) {
                idle = if (TikTokAccessibilityService.instance?.isBusy() == true) 0 else idle + 1
                Thread.sleep(5_000)
            }
            if (lock.isHeld) lock.release()
        }.apply { isDaemon = true }.start()
    }

    private fun wakeScreen(app: Context): Boolean {
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val lock = acquireWake(app)
        var waited = 0
        while (!pm.isInteractive && waited < 5_000) {
            Thread.sleep(250)
            waited += 250
        }
        if (waited > 0) Thread.sleep(1_500)
        if (!pm.isInteractive || keyguard(app).isKeyguardLocked) {
            lock.release()
            return false
        }
        if (waited > 0) Log.i(TAG, "auto: obrazovka rozsvietena")
        wakeLock = lock
        watchWake(lock)
        return true
    }
}
