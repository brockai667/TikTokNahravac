package sk.brock.nahravac

import android.accessibilityservice.AccessibilityService
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Nočné nahrávanie bez obsluhy: v nastavený čas (predvolene 4:00) rozsvieti a odomkne telefón ([Unlock]), obnoví feedy,
 * nahrá najnovší nový diel každého kanála (rovnaký výber ako veľké tlačidlo, [Feeds]) a potom telefón vráti na plochu,
 * zhasne a zamkne. Od začiatku až po zhasnutie je telefón ticho ([Silence]). Zapína ho majiteľ v appke; bez toho nič
 * nerobí. Vždy beží najviac jeden beh (aj skúška odomknutia).
 */
object NightRun {
    const val ACTION_RUN = "sk.brock.nahravac.NIGHT_RUN"
    const val ACTION_POSTPONED = "sk.brock.nahravac.NIGHT_POSTPONED"

    private const val REQ_DAILY = 10
    private const val REQ_POSTPONE = 11
    private const val REQ_SHOW = 12

    /** Strážca času celého behu (odomknutie, feedy aj nahrávanie). */
    private const val WATCHDOG_MS = 60 * 60_000L
    private const val POSTPONE_MS = 10 * 60_000L
    private const val MAX_POSTPONES = 6
    private const val MIN_BATTERY = 15
    private const val NET_WAIT_MS = 90_000L
    private const val SERVICE_WAIT_MS = 30_000L

    /** Po poslednom uverejnení ostane TikTok ešte takto dlho v popredí, kým sa video odošle. */
    private const val AFTER_LAST_POST_MS = 90_000L

    /** Pred zavretím TikToku najviac takto dlho čakať, kým dokončí odosielanie (potom sa nechá bežať). */
    private const val CLOSE_WAIT_MS = 60_000L

    /** Skúška odomknutia: čas na zamknutie a položenie telefónu tak, ako leží v noci. */
    private const val TEST_DELAY_MS = 60_000L

    /** Po zhasnutí sa ešte raz overí, či telefón niečo hneď znova nerozsvietilo. */
    private const val OFF_RECHECK_MS = 4_000L

    /** Doznenie: po zhasnutí ostane telefón ešte takto dlho ticho (TikTok po uverejnení posiela notifikácie). */
    private const val QUIET_TAIL_MS = 3 * 60_000L

    /** Doznenie sa skončí skôr, keď obrazovka svieti dlhšie než toto (niekto telefón zobral). */
    private const val TAIL_LIT_MS = 15_000L

    /**
     * Výsledok noci chodí potichu (IMPORTANCE_LOW: bez zvuku, vibrovania a rozsvietenia). Dôležitosť existujúceho
     * kanála appka meniť nesmie, preto nový kanál a starý hlasný [OLD_CHANNEL] sa zmaže.
     */
    private const val NOTIF_CHANNEL = "nocne-ticho"
    private const val NOTIF_TEST_CHANNEL = "skuska"
    private const val OLD_CHANNEL = "nocne"
    private const val NOTIF_ID = 2001
    private const val NOTIF_TEST_ID = 2002

    private val active = AtomicBoolean(false)

    fun isActive(): Boolean = active.get()

    // ------------------------------------------------------------------
    // Plánovanie
    // ------------------------------------------------------------------

    /** Najbližší čas [minutes] od polnoci (miestny čas), aspoň minútu od teraz (inak zajtra). */
    fun nextTrigger(minutes: Int, now: ZonedDateTime = ZonedDateTime.now()): Long {
        val zone = ZoneId.systemDefault()
        var at = LocalDate.now(zone).atTime(minutes / 60, minutes % 60).atZone(zone)
        if (!at.isAfter(now.plusMinutes(1))) at = LocalDate.now(zone).plusDays(1).atTime(minutes / 60, minutes % 60).atZone(zone)
        return at.toInstant().toEpochMilli()
    }

    /** Naplánuje najbližší nočný beh (ak je zapnutý), inak zruší budíky. */
    fun schedule(ctx: Context) {
        val app = ctx.applicationContext
        if (!Store.isNightOn(app)) {
            cancel(app)
            return
        }
        setAlarm(app, nextTrigger(Store.nightMinutes(app)), REQ_DAILY, ACTION_RUN)
    }

    fun cancel(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        am.cancel(operation(ctx, REQ_DAILY, ACTION_RUN))
        am.cancel(operation(ctx, REQ_POSTPONE, ACTION_POSTPONED))
    }

    /** Smie appka nastaviť presný budík? (Android 12-12L: SCHEDULE_EXACT_ALARM; 13+: USE_EXACT_ALARM, vždy áno.) */
    fun canExact(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || ctx.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    private fun operation(ctx: Context, req: Int, action: String): PendingIntent =
        PendingIntent.getBroadcast(
            ctx, req,
            Intent(ctx, NightAlarmReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** Presný budík (setAlarmClock prebudí telefón aj z Doze); bez povolenia aspoň nepresný. */
    private fun setAlarm(ctx: Context, at: Long, req: Int, action: String) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val op = operation(ctx, req, action)
        try {
            if (canExact(ctx)) {
                val show = PendingIntent.getActivity(
                    ctx, REQ_SHOW, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
                )
                am.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), op)
                return
            }
        } catch (e: SecurityException) {
            // povolenie medzitým odobraté -> nepresný budík nižšie
        }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
    }

    // ------------------------------------------------------------------
    // Budík
    // ------------------------------------------------------------------

    /** Denný budík: NAJPRV naplánuje zajtrajší, potom spustí beh. [done] ukončí goAsync hneď po štarte vlákna. */
    fun onDailyAlarm(ctx: Context, done: () -> Unit) {
        val app = ctx.applicationContext
        schedule(app)
        Store.setNightPostpones(app, 0)
        start(app, done)
    }

    fun onPostponedAlarm(ctx: Context, done: () -> Unit) = start(ctx.applicationContext, done)

    private fun start(app: Context, done: () -> Unit) {
        val once = AtomicBoolean(false)
        val release = { if (once.compareAndSet(false, true)) done() }
        if (!Store.isNightOn(app)) {
            release()
            return
        }
        if (!active.compareAndSet(false, true)) {
            // Beží iný nočný beh alebo skúška odomknutia.
            release()
            return
        }
        try {
            // Proces drží nažive služba dostupnosti (viazaná systémom) a wake lock behu.
            Thread {
                try {
                    runNight(app)
                } finally {
                    active.set(false)
                }
            }.start()
        } catch (e: Throwable) {
            active.set(false)
        } finally {
            release()
        }
    }

    // ------------------------------------------------------------------
    // Nočný beh
    // ------------------------------------------------------------------

    /** Stav jedného behu (pre záverečný krok). */
    private class Session {
        var svc: TikTokAccessibilityService? = null
        var wake: PowerManager.WakeLock? = null
        var weWoke = false
        var weUnlocked = false
        var userPresent = false
        /** Telefón je stíšený ([Silence]) - hlasitosť sa vráti až po zhasnutí. */
        var silenced = false
        /** Beh sa len odložil o 10 min (bez notifikácie). */
        var postponed = false
        /** Diagnostika zámku pri NO_KEYPAD (len identifikátory a počty, nikdy PIN ani texty). */
        var unlockDiag: String? = null
        /** Nahrávanie sa spustilo (na konci sa TikTok zavrie). */
        var ranUpload = false
        /** Čo sa urobilo pri zavretí TikToku (do výsledku noci). */
        var closeNote: String? = null
        /** Či telefón na konci naozaj zhasol (do výsledku noci). */
        var offNote: String? = null
    }

    private fun runNight(app: Context) {
        val startedAt = SystemClock.uptimeMillis()
        val deadline = startedAt + WATCHDOG_MS
        val pm = app.getSystemService(PowerManager::class.java)
        val cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nahravac:noc-cpu")
        cpu.setReferenceCounted(false)
        cpu.acquire(WATCHDOG_MS + 15 * 60_000L)
        val s = Session()
        var text: String? = null
        try {
            Silence.restoreIfPending(app) // zvyšok po spadnutom behu
            text = guards(app, s)
            if (text == null && !s.postponed) {
                // Ticho ešte pred rozsvietením obrazovky.
                Silence.start(app)
                s.silenced = true
                text = execute(app, s, deadline)
            }
        } catch (e: Exception) {
            text = "Nočné nahrávanie: chyba ${e.javaClass.simpleName}"
        } finally {
            if (s.svc != null && s.svc!!.overlayTouchedAt() > startedAt) s.userPresent = true
            val message = text
            try {
                // Notifikácia ešte pred zhasnutím (a bez zvuku), aby telefón potom už nič nerozsvietilo.
                finish(app, s) {
                    if (message != null && !s.postponed) notify(app, NOTIF_ID, NOTIF_CHANNEL, withClose(message, s))
                }
                if (message != null && !s.postponed) saveResult(app, message, s)
                if (s.silenced && !s.userPresent) quietTail(app, pm)
            } catch (e: InterruptedException) {
                // koniec doznenia
            } finally {
                // Až teraz, keď je TikTok zavretý a telefón zhasnutý, sa vráti hlasitosť.
                if (s.silenced) Silence.stop(app, pauseFirst = true)
                Unlock.release(cpu)
            }
        }
        if (text != null && !s.postponed) saveResult(app, text, s) // ešte raz, už aj s tým, ako dopadol zvuk na konci
    }

    /** Výsledok noci do appky; riadok „Koniec“ hovorí, či bol zvuk vypnutý a či telefón zhasol. */
    private fun saveResult(app: Context, text: String, s: Session) {
        val end = listOfNotNull(if (s.silenced) Silence.note() else null, s.offNote).joinToString(" · ")
        Store.setNightResult(app, withClose(text, s) + (if (end.isEmpty()) "" else "\nKoniec: $end"))
    }

    /** Telefón je zhasnutý, ale ešte chvíľu ostane ticho. Skončí hneď, ako ho niekto odomkne alebo dlhšie svieti. */
    private fun quietTail(app: Context, pm: PowerManager) {
        val end = SystemClock.uptimeMillis() + QUIET_TAIL_MS
        var litSince = 0L
        while (SystemClock.uptimeMillis() < end) {
            Thread.sleep(1_000)
            if (!pm.isInteractive) {
                litSince = 0L
                continue
            }
            val now = SystemClock.uptimeMillis()
            if (litSince == 0L) litSince = now
            if (!Unlock.isLocked(app) || now - litSince >= TAIL_LIT_MS) return
        }
    }

    private fun withClose(text: String, s: Session): String =
        text + (s.closeNote?.let { "\nZavretie TikToku: $it" } ?: "")

    /** Podmienky pred rozsvietením; vráti text neúspechu, null = pokračovať (alebo odložené: [Session.postponed]). */
    private fun guards(app: Context, s: Session): String? {
        val svc = waitService() ?: return fail("služba dostupnosti nebeží (po reštarte treba telefón raz odomknúť rukou)")
        if (Macro.load(app).isEmpty()) return fail("postup ešte nie je naučený")
        if (TikTokShare.installedPackage(app) == null) return fail("TikTok nie je nainštalovaný")
        val bm = app.getSystemService(BatteryManager::class.java)
        val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        if (!bm.isCharging && level in 0 until MIN_BATTERY) return fail("slabá batéria ($level %), telefón nie je na nabíjačke")
        val pm = app.getSystemService(PowerManager::class.java)
        val busy = when {
            svc.isBusy() -> "beží iné nahrávanie"
            inCall(app) -> "prebieha hovor"
            pm.isInteractive && !Unlock.isLocked(app) -> "telefón sa práve používa"
            else -> null
        }
        if (busy != null) {
            val skipped = postpone(app, busy)
            if (skipped == null) s.postponed = true
            return skipped
        }
        if (Unlock.keyguard(app).isDeviceSecure && (!PinStore.has(app) || Store.isNightPinBad(app))) {
            return fail("PIN nie je zadaný – zadaj ho v appke")
        }
        s.svc = svc
        return null
    }

    private fun fail(why: String) = "⚠ Nočné nahrávanie neprebehlo: $why."

    /** Odloží beh o 10 min (najviac 6×); potom ho vynechá. null = odložené bez správy. */
    private fun postpone(app: Context, why: String): String? {
        val n = Store.nightPostpones(app)
        if (n >= MAX_POSTPONES) return fail("$why (odložené ${MAX_POSTPONES}× po 10 min, dnes vynechané)")
        Store.setNightPostpones(app, n + 1)
        setAlarm(app, System.currentTimeMillis() + POSTPONE_MS, REQ_POSTPONE, ACTION_POSTPONED)
        Store.setNightResult(app, "Nočné nahrávanie odložené o 10 min: $why (${n + 1}/$MAX_POSTPONES).")
        return null
    }

    private fun waitService(): TikTokAccessibilityService? {
        val end = SystemClock.uptimeMillis() + SERVICE_WAIT_MS
        while (true) {
            TikTokAccessibilityService.instance?.let { return it }
            if (SystemClock.uptimeMillis() >= end) return null
            Thread.sleep(1_000)
        }
    }

    private fun inCall(app: Context): Boolean {
        val mode = app.getSystemService(AudioManager::class.java).mode
        return mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION || mode == AudioManager.MODE_RINGTONE
    }

    /** Rozsvietenie, odomknutie, feedy a nahrávanie. Vráti text výsledku. */
    private fun execute(app: Context, s: Session, deadline: Long): String {
        val svc = s.svc ?: return fail("služba dostupnosti nebeží")
        val pm = app.getSystemService(PowerManager::class.java)
        val unlockText = wakeAndUnlock(app, s)
        if (unlockText != null) return fail(unlockText) + (s.unlockDiag?.let { "\n$it" } ?: "")
        if (!pm.isInteractive) return fail("obrazovka zhasla (niekto stlačil bočné tlačidlo?)")

        waitNetwork(app)

        // Rovnaký výber ako veľké tlačidlo; každý kanál zvlášť, zlyhaný feed ešte 2×.
        val all: List<Channel> = try {
            Repo.loadChannels(app)
        } catch (e: Exception) {
            return fail("zoznam kanálov sa nedá načítať")
        }
        val channels = all.filter { Repo.isSupported(it) }
        val loaded = LinkedHashMap<String, List<Episode>>()
        val feedErrors = ArrayList<String>()
        for (ch in channels) {
            if (SystemClock.uptimeMillis() >= deadline) break
            try {
                loaded[ch.name] = Feeds.fetch(ch)
            } catch (e: Exception) {
                feedErrors.add(ch.name)
            }
        }
        val silent = channels.filter { ch -> loaded[ch.name]?.let { Feeds.isSilent(it) } == true }
            .map { it to (loaded[it.name] ?: emptyList()) }
        val items = Feeds.newestNotDone(app, channels) { loaded[it.name] }
        val extra = extraLines(feedErrors, silent)
        if (items.isEmpty()) return "Nočné nahrávanie: nič nové na nahratie.$extra"

        val latch = CountDownLatch(1)
        var report: Replayer.Report? = null
        val started = svc.runAll(items.map { Replayer.Item(it, it.text) }, unattended = true) { r ->
            report = r
            latch.countDown()
        }
        if (!started) {
            // Niekto medzitým spustil nahrávanie rukou -> telefón sa používa, nezamykať.
            s.userPresent = true
            return fail("beží iné nahrávanie")
        }
        s.ranUpload = true
        var watchdog = false
        val left = deadline - SystemClock.uptimeMillis()
        if (!latch.await(maxOf(left, 0L), TimeUnit.MILLISECONDS)) {
            watchdog = true
            svc.stopRun(byUser = false)
            latch.await(2, TimeUnit.MINUTES)
        }
        val r = report ?: return fail("nahrávanie neskončilo ani po zastavení") + extra
        if (r.userStopped) s.userPresent = true
        if (r.done > 0 || r.unsure.isNotEmpty()) {
            // TikTok nech video ešte odošle v popredí (zamknutie by ho mohlo prerušiť).
            sleepUntil(minOf(SystemClock.uptimeMillis() + AFTER_LAST_POST_MS, deadline + 5 * 60_000L))
        }
        val sb = StringBuilder("Nočné nahrávanie: ${r.done} ${Feeds.zZo(r.total)} ${r.total} hotové")
        if (r.failed.isNotEmpty()) sb.append("\nNepodarilo sa nahrať: ").append(r.failed.joinToString())
        if (r.unsure.isNotEmpty()) sb.append("\nNeoverené, pozri profil: ").append(r.unsure.joinToString())
        if (watchdog) sb.append("\nZastavené po 60 min (strážca času).")
        if (r.userStopped) sb.append("\nZastavené tlačidlom Stop.")
        r.error?.let { sb.append("\n").append(it) }
        return sb.toString() + extra
    }

    /** Nenačítané feedy a tiché fabriky (tie nie sú chyba nahrávania). */
    private fun extraLines(feedErrors: List<String>, silent: List<Pair<Channel, List<Episode>>>): String {
        val sb = StringBuilder()
        if (feedErrors.isNotEmpty()) sb.append("\nNenačítané (sieť): ").append(feedErrors.joinToString())
        if (silent.isNotEmpty()) sb.append("\nFabrika mlčí: ").append(Feeds.silentText(silent))
        return sb.toString()
    }

    /** Rozsvieti a odomkne; null = hotovo, inak dôvod neúspechu. */
    private fun wakeAndUnlock(app: Context, s: Session): String? {
        val svc = s.svc ?: return "služba dostupnosti nebeží"
        val pm = app.getSystemService(PowerManager::class.java)
        val wasInteractive = pm.isInteractive
        s.wake = Unlock.wake(app, WATCHDOG_MS + 5 * 60_000L)
        s.weWoke = !wasInteractive
        if (!pm.isInteractive) return "obrazovka sa nerozsvietila"
        if (!Unlock.isLocked(app)) return null
        svc.hideOverlay() // karta nesmie zakryť klávesnicu zámku
        val res = unlockOnce(app, svc)
        if (res == Unlock.Result.NO_KEYPAD) s.unlockDiag = Unlock.lastDiagnostic
        if (res == Unlock.Result.UNLOCKED || res == Unlock.Result.NOT_LOCKED) {
            s.weUnlocked = true
            Thread.sleep(800)
            return null
        }
        return unlockText(res)
    }

    /**
     * JEDEN pokus o odomknutie. Keď PIN nezabral (telefón ostal zamknutý), nočné nahrávanie sa vypne, kým majiteľ
     * PIN nezadá znova - opakované zlé PINy môžu telefón zablokovať alebo vymazať.
     */
    private fun unlockOnce(app: Context, svc: AccessibilityService): Unlock.Result {
        val pin = try {
            PinStore.load(app)
        } catch (e: Exception) {
            null
        }
        val res = try {
            Unlock.unlock(svc, pin)
        } finally {
            PinStore.wipe(pin)
        }
        if (res == Unlock.Result.WRONG) {
            Store.setNightPinBad(app, true)
            Store.setNightOn(app, false)
            cancel(app)
        }
        return res
    }

    private fun unlockText(res: Unlock.Result): String = when (res) {
        Unlock.Result.NO_PIN -> "PIN nie je uložený alebo sa nedá prečítať – zadaj ho v appke"
        Unlock.Result.NO_KEYPAD -> "klávesnica zámku sa nenašla celá, nič sa nezadalo (PIN ostáva)"
        Unlock.Result.PATTERN -> "zámok je vzor, ten appka nevie – nastav PIN"
        Unlock.Result.WRONG -> "telefón ostal po jedinom pokuse zamknutý (PIN nesedí?). Nočné nahrávanie je vypnuté, kým PIN nezadáš znova"
        Unlock.Result.SCREEN_OFF -> "obrazovka sa nerozsvietila"
        Unlock.Result.UNLOCKED, Unlock.Result.NOT_LOCKED -> "odomknuté"
    }

    private fun waitNetwork(app: Context): Boolean {
        val cm = app.getSystemService(ConnectivityManager::class.java)
        val end = SystemClock.uptimeMillis() + NET_WAIT_MS
        while (true) {
            val caps = try {
                cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            } catch (e: Exception) {
                null
            }
            if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            ) {
                return true
            }
            if (SystemClock.uptimeMillis() >= end) return false
            Thread.sleep(2_000)
        }
    }

    private fun sleepUntil(at: Long) {
        while (SystemClock.uptimeMillis() < at) Thread.sleep(500)
    }

    // ------------------------------------------------------------------
    // Záver
    // ------------------------------------------------------------------

    /**
     * Vždy na konci: ak sme telefón rozsvietili / odomkli MY a používateľ nezasiahol (Stop, dotyk karty), plocha
     * (po nahrávaní aj zavretie TikToku, ak už nič neodosiela), [beforeOff] (notifikácia), skrytie karty (príznak
     * „obrazovka nezhasne“), uvoľnenie wake locku a zhasnutie so zamknutím (Android 9+), ktoré sa overí a prípadne
     * zopakuje. Zavretie TikToku zhasnutiu nikdy nezabráni.
     */
    private fun finish(app: Context, s: Session, beforeOff: () -> Unit = {}) {
        val svc = s.svc
        val ours = s.weWoke || s.weUnlocked
        val pm = app.getSystemService(PowerManager::class.java)
        val lockIt = ours && !s.userPresent && svc != null && pm.isInteractive
        if (svc != null && s.userPresent && s.ranUpload) {
            // Majiteľ stlačil Stop: telefón mu nezamkneme, ale otvorený TikTok nesmie začať hrať, keď sa vráti hlasitosť.
            try {
                if (Nodes.tiktokRoots(svc).isNotEmpty()) {
                    svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                    Thread.sleep(800)
                }
            } catch (e: Exception) {
            }
        }
        if (lockIt && svc != null) {
            try {
                if (s.ranUpload) {
                    s.closeNote = svc.closeTikTok(CLOSE_WAIT_MS)
                } else {
                    svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
                }
                Thread.sleep(800)
            } catch (e: Exception) {
            }
        }
        try {
            beforeOff()
        } catch (e: Exception) {
        }
        // Karta drží obrazovku zapnutú: bez používateľa preč (aj keď obrazovka medzitým zhasla).
        if (svc != null && ours && !s.userPresent) {
            svc.hideOverlay()
            try {
                Thread.sleep(300)
            } catch (e: InterruptedException) {
            }
        }
        Unlock.release(s.wake)
        s.wake = null
        if (svc == null || !ours) return
        s.offNote = when {
            s.userPresent -> "telefón ostal zapnutý (niekto ťukol na kartu)"
            !turnOff(svc, pm) -> "⚠ telefón sa nepodarilo zhasnúť"
            else -> "telefón zhasol"
        }
    }

    /** Zhasne telefón a o chvíľu overí, že ostal zhasnutý (inak ešte raz). */
    private fun turnOff(svc: TikTokAccessibilityService, pm: PowerManager): Boolean = try {
        if (svc.screenOff()) Thread.sleep(OFF_RECHECK_MS)
        !pm.isInteractive || svc.screenOff()
    } catch (e: Exception) {
        !pm.isInteractive
    }

    // ------------------------------------------------------------------
    // Skúška odomknutia
    // ------------------------------------------------------------------

    /**
     * „Vyskúšať odomknutie“: o 60 s (čas na zamknutie a položenie ako v noci) rozsvieti zhasnutú obrazovku, odomkne
     * (jeden pokus, rovnaké pravidlo ako v noci), prejde na plochu a zamkne. Výsledok v notifikácii (pri NO_KEYPAD aj
     * diagnostika). False = už niečo beží.
     */
    fun testUnlock(ctx: Context): Boolean {
        val app = ctx.applicationContext
        if (!active.compareAndSet(false, true)) return false
        Thread {
            val pm = app.getSystemService(PowerManager::class.java)
            val cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nahravac:test")
            cpu.setReferenceCounted(false)
            cpu.acquire(4 * 60_000L)
            val s = Session()
            var text = "chyba"
            try {
                Thread.sleep(TEST_DELAY_MS)
                val svc = TikTokAccessibilityService.instance
                text = when {
                    svc == null -> "služba dostupnosti nebeží"
                    pm.isInteractive && !Unlock.isLocked(app) -> "telefón nebol zamknutý – zamkni ho bočným tlačidlom a skús znova"
                    else -> {
                        s.svc = svc
                        Silence.start(app)
                        s.silenced = true
                        val wasInteractive = pm.isInteractive
                        s.wake = Unlock.wake(app, 2 * 60_000L)
                        s.weWoke = !wasInteractive
                        if (!Unlock.isLocked(app)) {
                            "telefón sa nezamkol (zámok sa zapína s oneskorením?) – odomknutie nebolo treba"
                        } else {
                            svc.hideOverlay()
                            val note = if (wasInteractive) "\n(obrazovka svietila už pred skúškou – v noci je zhasnutá)" else ""
                            val result = when (val res = unlockOnce(app, svc)) {
                                Unlock.Result.UNLOCKED, Unlock.Result.NOT_LOCKED -> {
                                    s.weUnlocked = true
                                    Thread.sleep(1_500)
                                    "✔ odomknutie funguje"
                                }
                                Unlock.Result.NO_KEYPAD -> unlockText(res) + (Unlock.lastDiagnostic?.let { "\n$it" } ?: "")
                                else -> unlockText(res)
                            }
                            result + note
                        }
                    }
                }
            } catch (e: Exception) {
                text = "chyba ${e.javaClass.simpleName}"
            } finally {
                try {
                    finish(app, s)
                } finally {
                    if (s.silenced) Silence.stop(app, pauseFirst = true)
                    Unlock.release(cpu)
                    active.set(false)
                }
            }
            val end = listOfNotNull(if (s.silenced) Silence.note() else null, s.offNote).joinToString(" · ")
            // Skúška je cez deň a majiteľ na ňu čaká - táto notifikácia zvuk mať smie.
            notify(app, NOTIF_TEST_ID, NOTIF_TEST_CHANNEL, "Skúška odomknutia: $text" + (if (end.isEmpty()) "" else "\n$end"))
        }.start()
        return true
    }

    // ------------------------------------------------------------------
    // Notifikácia
    // ------------------------------------------------------------------

    private fun notify(app: Context, id: Int, channel: String, text: String) {
        try {
            val nm = app.getSystemService(NotificationManager::class.java)
            nm.deleteNotificationChannel(OLD_CHANNEL)
            nm.createNotificationChannel(
                if (channel == NOTIF_TEST_CHANNEL) {
                    NotificationChannel(channel, app.getString(R.string.notif_test_channel), NotificationManager.IMPORTANCE_DEFAULT)
                } else {
                    NotificationChannel(channel, app.getString(R.string.notif_night_channel), NotificationManager.IMPORTANCE_LOW)
                }
            )
            val open = PendingIntent.getActivity(app, id, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val title = text.lineSequence().first()
            val n = Notification.Builder(app, channel)
                .setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle(title)
                .setContentText(text.lineSequence().drop(1).joinToString(" · ").ifEmpty { title })
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            nm.notify(id, n)
        } catch (e: Exception) {
            // bez povolenia na notifikácie ostane výsledok aspoň v appke
        }
    }
}

/** Budík nočného behu (neexportovaný; PendingIntent ho spúšťa s identitou appky). */
class NightAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            NightRun.ACTION_RUN -> {
                val pending = goAsync()
                NightRun.onDailyAlarm(context) { pending.finish() }
            }
            NightRun.ACTION_POSTPONED -> {
                val pending = goAsync()
                NightRun.onPostponedAlarm(context) { pending.finish() }
            }
        }
    }
}

/** Po štarte telefónu, aktualizácii appky a zmene času / pásma znova naplánuje budík (systém budíky zabúda). */
class NightBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED -> {
                Silence.restoreIfPending(context)
                NightRun.schedule(context)
            }
        }
    }
}
