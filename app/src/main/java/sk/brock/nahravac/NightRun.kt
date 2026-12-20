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
 * nahrá najnovší nový diel každého kanála (rovnaký výber ako veľké tlačidlo, [Feeds]) a potom telefón vráti na plochu
 * a zamkne. Zapína ho majiteľ v appke; bez toho nič nerobí. Vždy beží najviac jeden beh (aj skúška odomknutia).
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

    private const val NOTIF_CHANNEL = "nocne"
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
        var muted = false
        /** Beh sa len odložil o 10 min (bez notifikácie). */
        var postponed = false
        /** Diagnostika zámku pri NO_KEYPAD (len identifikátory a počty, nikdy PIN ani texty). */
        var unlockDiag: String? = null
        /** Nahrávanie sa spustilo (na konci sa TikTok zavrie). */
        var ranUpload = false
        /** Čo sa urobilo pri zavretí TikToku (do výsledku noci). */
        var closeNote: String? = null
    }

    private fun runNight(app: Context) {
        val startedAt = SystemClock.uptimeMillis()
        val deadline = startedAt + WATCHDOG_MS
        val pm = app.getSystemService(PowerManager::class.java)
        val cpu = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nahravac:noc-cpu")
        cpu.setReferenceCounted(false)
        cpu.acquire(WATCHDOG_MS + 10 * 60_000L)
        val s = Session()
        var text: String? = null
        try {
            restoreVolume(app) // zvyšok po spadnutom behu
            text = guards(app, s)
            if (text == null && !s.postponed) text = execute(app, s, deadline)
        } catch (e: Exception) {
            text = "Nočné nahrávanie: chyba ${e.javaClass.simpleName}"
        } finally {
            if (s.svc != null && s.svc!!.overlayTouchedAt() > startedAt) s.userPresent = true
            if (s.muted) restoreVolume(app)
            finish(app, s)
            Unlock.release(cpu)
        }
        if (text != null && s.closeNote != null) text += "\nZavretie TikToku: ${s.closeNote}"
        if (text != null && !s.postponed) {
            Store.setNightResult(app, text)
            notify(app, NOTIF_ID, text)
        }
    }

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
        mute(app, s)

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
    // Hlasitosť
    // ------------------------------------------------------------------

    /** Stíši médiá (TikTok by o 4:00 hral nahlas); pôvodná hlasitosť sa uloží aj na disk (pád procesu). */
    private fun mute(app: Context, s: Session) {
        try {
            val am = app.getSystemService(AudioManager::class.java)
            if (Store.nightSavedVolume(app) < 0) Store.setNightSavedVolume(app, am.getStreamVolume(AudioManager.STREAM_MUSIC))
            s.muted = true
            am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        } catch (e: Exception) {
            // napr. režim Nerušiť nedovolí zmenu
        }
    }

    private fun restoreVolume(app: Context) {
        val v = Store.nightSavedVolume(app)
        if (v < 0) return
        try {
            app.getSystemService(AudioManager::class.java).setStreamVolume(AudioManager.STREAM_MUSIC, v, 0)
        } catch (e: Exception) {
        }
        Store.setNightSavedVolume(app, -1)
    }

    /** Po páde procesu počas behu (appka, štart telefónu): vráti hlasitosť, ak práve nebeží nočný beh. */
    fun restoreVolumeIfPending(ctx: Context) {
        if (!active.get()) restoreVolume(ctx.applicationContext)
    }

    // ------------------------------------------------------------------
    // Záver
    // ------------------------------------------------------------------

    /**
     * Vždy na konci: ak sme telefón rozsvietili / odomkli MY a používateľ nezasiahol (Stop, dotyk karty), plocha
     * (po nahrávaní aj zavretie TikToku, ak už nič neodosiela), skrytie karty (príznak „obrazovka nezhasne“),
     * uvoľnenie wake locku a zamknutie (Android 9+). Zavretie TikToku zamknutiu nikdy nezabráni.
     */
    private fun finish(app: Context, s: Session) {
        val svc = s.svc
        val ours = s.weWoke || s.weUnlocked
        val pm = app.getSystemService(PowerManager::class.java)
        val lockIt = ours && !s.userPresent && svc != null && pm.isInteractive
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
        if (lockIt && svc != null && Build.VERSION.SDK_INT >= 28) {
            try {
                svc.performGlobalAction(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
            } catch (e: Exception) {
            }
        }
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
                finish(app, s)
                Unlock.release(cpu)
                active.set(false)
            }
            notify(app, NOTIF_TEST_ID, "Skúška odomknutia: $text")
        }.start()
        return true
    }

    // ------------------------------------------------------------------
    // Notifikácia
    // ------------------------------------------------------------------

    private fun notify(app: Context, id: Int, text: String) {
        try {
            val nm = app.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(NOTIF_CHANNEL, app.getString(R.string.notif_night_channel), NotificationManager.IMPORTANCE_DEFAULT)
            )
            val open = PendingIntent.getActivity(app, id, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            val title = text.lineSequence().first()
            val n = Notification.Builder(app, NOTIF_CHANNEL)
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
                NightRun.restoreVolumeIfPending(context)
                NightRun.schedule(context)
            }
        }
    }
}
