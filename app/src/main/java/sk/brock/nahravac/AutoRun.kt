package sk.brock.nahravac

import android.app.KeyguardManager
import android.content.Context
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/** Samočinné nahrávanie: spoločná logika výberu dielov pre [RunAllReceiver] aj päťminútový časovač služby dostupnosti. */
object AutoRun {
    private const val TAG = RunAllReceiver.TAG

    /** Najviac toľko samočinných spustení jedného dielu; potom ho samočinný režim vynechá (ručný beh ide ďalej). */
    const val MAX_TRIES = 3

    private val checking = AtomicBoolean(false)

    @Volatile
    private var lastState = ""

    /** Koľko dielov kanála sa načíta na výber (diely z budúcnosti sa už pri načítaní vynechajú). */
    const val FETCH_LIMIT = 30

    /**
     * Čistý výber jedného dielu sady: [oldestFirst] sú vydané diely od najstaršieho; prvý diel, ktorý ešte treba
     * (nie je hotový na TikToku a má ešte pokusy, alebo je hotový a čakajú naň YouTube/Instagram), vyhrá.
     * Vráti dvojicu (diel, len mobil) alebo null.
     */
    fun <T> pickNext(oldestFirst: List<T>, isDone: (T) -> Boolean, hasTriesLeft: (T) -> Boolean, phonePending: (T) -> Boolean): Pair<T, Boolean>? {
        for (e in oldestFirst) {
            if (isDone(e)) {
                if (phonePending(e)) return e to true
            } else if (hasTriesLeft(e)) {
                return e to false
            }
        }
        return null
    }

    /**
     * Najstarší nehotový vydaný diel každého kanála (nie starší než 24 h, pozri [PhonePosts.isFresh]), jeden na kanál a beh;
     * pri [auto] sa vynechajú diely, ktoré už mali [MAX_TRIES] samočinné pokusy.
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
                val eps = Repo.fetchEpisodes(ch, FETCH_LIMIT).filter { PhonePosts.isFresh(it) }.sortedBy { Repo.instantOf(it.due) }
                val pick = pickNext(
                    eps,
                    isDone = { Store.isDone(app, it.key) || !it.allows("tiktok") },   // klip len pre YouTube/Instagram sa na TikTok nedáva
                    hasTriesLeft = { !auto || Store.autoTries(app, it.key) < MAX_TRIES },
                    phonePending = { PhonePosts.pending(app, it, phone).isNotEmpty() },
                ) ?: continue
                items.add(Replayer.Item(pick.first, pick.first.text, phoneOnly = pick.second))
            } catch (e: Exception) {
                Log.w(TAG, "kanal ${ch.name}: ${e.message}")
            }
        }
        return items
    }

    /** Jedna samočinná kontrola (časovač: [source] = "timer", shell: "shell"). Beží na vlastnom vlákne. */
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
            return
        }
        if (!checking.compareAndSet(false, true)) {
            note("preskocene – kontrola uz bezi")
            return
        }
        Thread {
            try {
                val items = collect(app, true)
                val svc = TikTokAccessibilityService.instance
                if (items.isEmpty()) {
                    val subs = dueSubmits(app)
                    if (subs.isEmpty()) {
                        note("ziadny novy diel")
                    } else if (!wakeScreen(app)) {
                        note("preskocene – obrazovka sa nerozsvietila")
                    } else if (svc?.runSubmits(subs) == true) {
                        Log.i(TAG, "auto: kampane (${subs.size})")
                        lastState = "kampane"
                    } else {
                        note("preskocene – sluzba je zaneprazdnena")
                    }
                } else if (!wakeScreen(app)) {
                    note("preskocene – obrazovka sa nerozsvietila")
                } else if (svc?.runAll(items) == true) {
                    for (item in items) Store.addAutoTry(app, item.episode.key)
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

    /** Najviac toľko pokusov na odoslanie jedného Instagram/YouTube príspevku do kampane. */
    const val MAX_SUBMIT_TRIES = 6

    /** Nehotové príspevky s < [MAX_SUBMIT_TRIES] pokusmi, ktorých okno (due + 2 min až due + 28 min) práve beží, podľa due. Volať mimo hlavného vlákna. */
    fun dueSubmits(app: Context): List<Submit> {
        val now = java.time.Instant.now()
        val feed = Repo.fetchSubmits(app)
        val ids = feed.map { it.id }.toSet()
        return (feed + PhonePosts.localSubmits(app).filter { it.id !in ids }).filter { s ->
            val due = s.dueAt ?: return@filter false
            !Store.isSubmitDone(app, s.id) && Store.submitTries(app, s.id) < MAX_SUBMIT_TRIES &&
                !now.isBefore(due.plusSeconds(2 * 60L)) && !now.isAfter(due.plusSeconds(28 * 60L))
        }.sortedBy { it.dueAt }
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
        if (svc.isBusy()) return "uz nieco bezi"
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
