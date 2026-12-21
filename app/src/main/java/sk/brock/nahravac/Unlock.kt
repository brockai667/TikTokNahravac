package sk.brock.nahravac

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.lang.ref.WeakReference
import java.nio.CharBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Nočné rozsvietenie a odomknutie telefónu (len pre [NightRun]). Volať mimo hlavného vlákna.
 *
 * TVRDÉ PRAVIDLO: najviac JEDEN pokus o PIN za beh. Kým sa nezadá prvá číslica, overí sa, že na obrazovke je celá
 * klávesnica (všetkých 10 číslic); inak sa odíde bez jediného ťuku (to nie je zlý PIN). Zámok obrazovky sa nikdy
 * neukladá do diagnostiky ani do logu a PIN sa nikde nevypisuje. Diagnostika ([lastDiagnostic]) obsahuje len
 * identifikátory, triedy a počty - nikdy texty ani popisy uzlov (na zamknutej obrazovke sú súkromné notifikácie).
 */
object Unlock {
    enum class Result {
        /** Telefón nebol zamknutý (alebo stačilo potiahnuť). */
        NOT_LOCKED,
        /** Odomknuté PINom / heslom. */
        UNLOCKED,
        /** PIN nie je uložený. */
        NO_PIN,
        /** Klávesnica / pole hesla sa nenašlo celé - nič sa nezadalo (nepočíta sa ako zlý PIN). */
        NO_KEYPAD,
        /** Zámok je vzor - nepodporované, nič sa nezadalo. */
        PATTERN,
        /** PIN sa zadal, ale telefón ostal zamknutý (jediný pokus sa minul). */
        WRONG,
        /** Obrazovka sa nerozsvietila. */
        SCREEN_OFF,
    }

    private const val SYSTEMUI = "com.android.systemui"
    private const val KEYPAD_WAIT_MS = 4_000L
    private const val POLL_MS = 250L
    private const val UNLOCK_WAIT_MS = 6_000L

    /** Najviac toľko sa čaká, kým je zamknutá obrazovka pripravená (okno SystemUI existuje). */
    private const val READY_WAIT_MS = 5_000L

    /** Po requestDismissKeyguard sa na klávesnicu čaká najviac toľko. */
    private const val DISMISS_WAIT_MS = 6_000L

    /** Vlastný zámok obrazovky počas celého odomykania (najviac toľko). */
    private const val HOLD_MS = 90_000L

    /** Ochrana pred náhodným dotykom (Samsung): najviac toľko ťahov za jedno volanie a za celé odomykanie. */
    private const val GUARD_TRIES = 3
    private const val GUARD_TOTAL = 6

    /** Po ťahu sa čaká najviac toľko, kým ochrana zmizne. */
    private const val GUARD_WAIT_MS = 2_000L

    /** Smery ťahu (x, y) pre 1., 2. a 3. pokus: nahor, doprava, doľava nadol. */
    private val GUARD_DIRS = arrayOf(floatArrayOf(0f, -1f), floatArrayOf(1f, 0f), floatArrayOf(-0.7071f, 0.7071f))

    /** Trvanie ťahu (ms) a násobok vzdialenosti pre 1., 2. a 3. pokus (ďalší je dlhší a pomalší). */
    private val GUARD_MS = longArrayOf(650L, 850L, 1_100L)
    private val GUARD_REACH = floatArrayOf(1.0f, 1.15f, 1.3f)

    private val ENTER_LABELS = listOf("OK", "Enter", "Done", "Hotovo", "Potvrdiť", "Zadať", "Pokračovať")

    /** Identifikátory zaujímavé pre diagnostiku klávesnice (idú v zozname dopredu). */
    private val DIAG_ID_HINT = Regex("key|pin|bouncer|lock|pass|pad|security|digit", RegexOption.IGNORE_CASE)

    private val main = Handler(Looper.getMainLooper())

    /**
     * Krátky bezpečný popis toho, čo telefón videl pri poslednom [Result.NO_KEYPAD] (null = nebolo). Len počty,
     * balíky, typy okien, identifikátory uzlov a výsledky krokov; nikdy PIN, číslice, texty ani popisy.
     */
    @Volatile
    var lastDiagnostic: String? = null
        private set

    fun keyguard(ctx: Context): KeyguardManager = ctx.getSystemService(KeyguardManager::class.java)

    fun isLocked(ctx: Context): Boolean = keyguard(ctx).isKeyguardLocked

    /**
     * Rozsvieti obrazovku a drží ju (najviac [timeoutMs]). Vráti zámok - volajúci ho VŽDY uvoľní ([release]).
     * Keď sa obrazovka do 5 s nerozsvieti (Android 14+ môže príznak ACQUIRE_CAUSES_WAKEUP ignorovať), skúsi ju
     * rozsvietiť priehľadnou aktivitou [WakeActivity].
     */
    @Suppress("DEPRECATION")
    fun wake(ctx: Context, timeoutMs: Long): PowerManager.WakeLock {
        val pm = ctx.getSystemService(PowerManager::class.java)
        val lock = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "nahravac:noc",
        )
        lock.setReferenceCounted(false)
        lock.acquire(timeoutMs)
        if (!waitInteractive(pm, 5_000L)) {
            try {
                ctx.startActivity(
                    Intent(ctx, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                )
            } catch (e: Exception) {
                // bez zálohy
            }
            waitInteractive(pm, 5_000L)
        }
        return lock
    }

    fun release(lock: PowerManager.WakeLock?) {
        try {
            if (lock != null && lock.isHeld) lock.release()
        } catch (e: Exception) {
        }
    }

    private fun waitInteractive(pm: PowerManager, ms: Long): Boolean {
        val end = SystemClock.uptimeMillis() + ms
        while (!pm.isInteractive && SystemClock.uptimeMillis() < end) Thread.sleep(POLL_MS)
        return pm.isInteractive
    }

    /**
     * Odomkne zamknutý telefón PINom [pin] (pole nemení - vynuluje ho volajúci). Postup: čakanie na zamknutú
     * obrazovku → klávesnica už je? → requestDismissKeyguard (systém ukáže klávesnicu sám, bez dotyku) → záloha:
     * potiahnutie nahor (druhé dlhšie a pomalšie) → kontrola, že sú tam všetky číslice → číslice (ACTION_CLICK,
     * inak ťuk) → OK/Enter, len ak je telefón stále zamknutý. Heslo s písmenami: ACTION_SET_TEXT + Enter.
     * Vzor: nepodporované. Vyvolanie klávesnice nie je pokus o PIN.
     */
    fun unlock(service: AccessibilityService, pin: CharArray?): Result {
        lastDiagnostic = null
        val pm = service.getSystemService(PowerManager::class.java)
        if (!pm.isInteractive) return Result.SCREEN_OFF
        if (!isLocked(service)) return Result.NOT_LOCKED
        if (!keyguard(service).isDeviceSecure) {
            // Zámok bez PINu (potiahnutie): stačí gesto (najprv preč ochrana pred náhodným dotykom).
            val t = Trace()
            t.screen = holdScreen(service)
            try {
                clearGuard(service, t)
                swipeUp(service, null, slow = false)
                return if (waitUnlocked(service)) Result.NOT_LOCKED else Result.NO_KEYPAD
            } finally {
                release(t.screen)
            }
        }
        if (pin == null || pin.isEmpty()) return Result.NO_PIN

        val trace = Trace()
        // Obrazovka nesmie počas odomykania zhasnúť (vlastný zámok; keď aj tak zhasne, keepAwake ju znova rozsvieti).
        trace.screen = holdScreen(service)
        try {
            val bouncer = showBouncer(service, trace)
            if (!isLocked(service)) return Result.NOT_LOCKED
            val res = when (bouncer) {
                null -> Result.NO_KEYPAD
                is Bouncer.Pattern -> Result.PATTERN
                is Bouncer.Keypad -> enterPin(service, bouncer, pin)
                is Bouncer.Password -> enterPassword(service, bouncer, pin)
            }
            if (res == Result.NO_KEYPAD) {
                lastDiagnostic = try {
                    describe(service, trace)
                } catch (e: Exception) {
                    "Diag: chyba ${e.javaClass.simpleName}"
                }
            }
            return res
        } finally {
            // Priehľadná aktivita nesmie ostať visieť nad zámkom (telefón ostane zamknutý, ak sa nič nezadalo).
            BouncerActivity.close()
            release(trace.screen)
            trace.screen = null
        }
    }

    // ------------------------------------------------------------------
    // Vyvolanie klávesnice (bez pokusu o PIN)
    // ------------------------------------------------------------------

    /** Čo sa dialo pri vyvolávaní klávesnice (len pre diagnostiku). */
    private class Trace {
        var readyMs = -1L
        var path = "-"
        val gestures = ArrayList<String>()

        /** Vlastný zámok obrazovky počas odomykania (uvoľní sa v finally). */
        var screen: PowerManager.WakeLock? = null

        /** Koľkokrát obrazovka zhasla a znova sa rozsvietila. */
        var rewakes = 0

        /** Ochrana pred náhodným dotykom: videná?, počet ťahov, výsledky ťahov, posledný výsledok. */
        var guardSeen = false
        var drags = 0
        val guardLog = ArrayList<String>()
        var guard = "-"
    }

    private fun showBouncer(service: AccessibilityService, t: Trace): Bouncer? {
        BouncerActivity.reset()
        // 1) Zamknutá obrazovka musí byť pripravená (po prebudení z hlbokého spánku býva pomalá).
        val start = SystemClock.uptimeMillis()
        if (waitSystemUi(service, READY_WAIT_MS)) t.readyMs = SystemClock.uptimeMillis() - start
        // 1b) Ochrana pred náhodným dotykom (v tme) blokuje všetko - zámok sa musí vytiahnuť z kruhu.
        clearGuard(service, t)
        // 2) Klávesnica už je?
        findBouncer(service, 600L, t)?.let {
            t.path = "už bola"
            return it
        }
        if (!isLocked(service)) return null
        // 3) Bez dotyku: systém ukáže klávesnicu sám (funguje aj pri zakrytom senzore priblíženia).
        clearGuard(service, t) // ochrana sa môže objaviť neskoro
        if (!isLocked(service)) return null
        if (BouncerActivity.start(service)) {
            findBouncer(service, DISMISS_WAIT_MS, t)?.let {
                t.path = "systém"
                return it
            }
        }
        // 4) Záloha: potiahnutia (druhé dlhšie a pomalšie). Priehľadná aktivita musí najprv preč - zakrýva zámok
        //    a potiahnutie by skončilo na nej, nie na zamknutej obrazovke.
        BouncerActivity.close()
        Thread.sleep(700)
        for (slow in listOf(false, true)) {
            if (!isLocked(service)) return null
            clearGuard(service, t)
            if (!isLocked(service)) return null
            swipeUp(service, t, slow)
            findBouncer(service, KEYPAD_WAIT_MS, t)?.let {
                t.path = if (slow) "potiahnutie 2" else "potiahnutie 1"
                return it
            }
        }
        return null
    }

    // ------------------------------------------------------------------
    // Ochrana pred náhodným dotykom (Samsung „Accidental touch protection“)
    // ------------------------------------------------------------------

    /** Uzol patrí ochrane: id obsahuje „unintentional_“ alebo končí na locker_img_view / locker_image_ring. */
    private fun isGuardId(id: String?): Boolean {
        val s = id?.substringAfter(":id/") ?: return false
        return s.contains("unintentional_") || s.endsWith("locker_img_view") || s.endsWith("locker_image_ring")
    }

    private fun guardNodes(service: AccessibilityService): List<AccessibilityNodeInfo> =
        systemUiNodes(service).filter { it.isVisibleToUser && isGuardId(it.viewIdResourceName) }

    private fun idEnds(n: AccessibilityNodeInfo, suffix: String): Boolean =
        n.viewIdResourceName?.substringAfter(":id/")?.endsWith(suffix) == true

    /**
     * Ak je na obrazovke ochrana pred náhodným dotykom, vytiahne zámok z kruhu (najviac [GUARD_TRIES] ťahov, každý
     * ďalší iným smerom, dlhší a pomalší). True = ochrana tam nie je (alebo zmizla). Nie je to pokus o PIN.
     */
    private fun clearGuard(service: AccessibilityService, t: Trace): Boolean {
        keepAwake(service, t)
        var nodes = guardNodes(service)
        if (nodes.isEmpty()) return true
        t.guardSeen = true
        for (i in 0 until GUARD_TRIES) {
            if (t.drags >= GUARD_TOTAL) break
            if (!isLocked(service)) return true
            val status = dragLock(service, nodes, i)
            t.drags++
            t.guardLog.add(status)
            val end = SystemClock.uptimeMillis() + GUARD_WAIT_MS
            while (true) {
                Thread.sleep(POLL_MS)
                keepAwake(service, t)
                nodes = guardNodes(service)
                if (nodes.isEmpty()) {
                    t.guard = "ťah ${i + 1}/$GUARD_TRIES $status"
                    Thread.sleep(300) // zamknutá obrazovka sa po ochrane ešte vykresľuje
                    return true
                }
                if (SystemClock.uptimeMillis() >= end) break
            }
        }
        t.guard = "neodstránená"
        return false
    }

    /**
     * Jeden ťah: stlačiť stred ikony zámku (locker_img_view, inak unintentional_locker_img) a v JEDNOM súvislom ťahu ho
     * vytiahnuť von z kruhu (locker_image_ring). Vzdialenosť = max(polomer kruhu × 1,8; 35 % šírky obrazovky) × násobok
     * pokusu. Na začiatku ťahu je krátke chvenie na mieste (≈ podržanie prsta), potom priamka von.
     */
    private fun dragLock(service: AccessibilityService, nodes: List<AccessibilityNodeInfo>, attempt: Int): String {
        val i = attempt.coerceIn(0, GUARD_DIRS.size - 1)
        val iconNode = nodes.firstOrNull { idEnds(it, "locker_img_view") && !Nodes.bounds(it).isEmpty }
            ?: nodes.filter { idEnds(it, "unintentional_locker_img") && !Nodes.bounds(it).isEmpty }
                .minByOrNull { Nodes.bounds(it).width() * Nodes.bounds(it).height() }
        val ringNode = nodes.firstOrNull { idEnds(it, "locker_image_ring") && !Nodes.bounds(it).isEmpty }
        val icon = iconNode?.let { Nodes.bounds(it) }
        val ring = ringNode?.let { Nodes.bounds(it) }
        val c = icon ?: ring ?: return "bez ikony"
        val cx = c.exactCenterX()
        val cy = c.exactCenterY()
        val size = Nodes.screenSize(service)
        val radius = if (ring != null) maxOf(ring.width(), ring.height()) / 2f else maxOf(c.width(), c.height()).toFloat()
        val dist = maxOf(radius * 1.8f, size.x * 0.35f) * GUARD_REACH[i]
        val dx = GUARD_DIRS[i][0]
        val dy = GUARD_DIRS[i][1]
        val maxX = (size.x - 4).coerceAtLeast(5).toFloat()
        val maxY = (size.y - 4).coerceAtLeast(5).toFloat()
        val sx = cx.coerceIn(4f, maxX)
        val sy = cy.coerceIn(4f, maxY)
        val tx = (sx + dx * dist).coerceIn(4f, maxX)
        val ty = (sy + dy * dist).coerceIn(4f, maxY)
        val path = Path().apply {
            moveTo(sx, sy)
            // Chvenie ±4 px na mieste: ≈ 12 % trvania ťahu prst stojí na ikone (čas sa delí podľa dĺžky dráhy).
            val wiggles = (dist * 0.12f / 8f).toInt().coerceIn(2, 12)
            for (k in 0 until wiggles) {
                val ox = if (k % 2 == 0) 4f else -4f
                lineTo((sx + ox).coerceIn(4f, maxX), sy)
            }
            lineTo(sx, sy)
            lineTo(tx, ty)
        }
        return gesture(service, path, GUARD_MS[i])
    }

    // ------------------------------------------------------------------
    // Obrazovka počas odomykania
    // ------------------------------------------------------------------

    @Suppress("DEPRECATION")
    private fun holdScreen(ctx: Context): PowerManager.WakeLock? = try {
        ctx.getSystemService(PowerManager::class.java).newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
            "nahravac:odomykanie",
        ).apply {
            setReferenceCounted(false)
            acquire(HOLD_MS)
        }
    } catch (e: Exception) {
        null
    }

    /** Keď obrazovka počas odomykania zhasla: nový zámok s rozsvietením, inak priehľadná aktivita [WakeActivity]. */
    private fun keepAwake(ctx: Context, t: Trace) {
        val pm = ctx.getSystemService(PowerManager::class.java)
        if (pm.isInteractive) return
        t.rewakes++
        release(t.screen)
        t.screen = holdScreen(ctx)
        if (waitInteractive(pm, 1_500L)) return
        try {
            ctx.startActivity(
                Intent(ctx, WakeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            )
        } catch (e: Exception) {
        }
        waitInteractive(pm, 3_000L)
    }

    private fun waitSystemUi(service: AccessibilityService, ms: Long): Boolean {
        val end = SystemClock.uptimeMillis() + ms
        while (true) {
            if (systemUiRoots(service).isNotEmpty()) return true
            if (SystemClock.uptimeMillis() >= end) return false
            Thread.sleep(POLL_MS)
        }
    }

    // ------------------------------------------------------------------
    // Bouncer
    // ------------------------------------------------------------------

    private sealed class Bouncer {
        class Keypad(val keys: Map<Int, AccessibilityNodeInfo>) : Bouncer()
        class Password(val field: AccessibilityNodeInfo) : Bouncer()
        object Pattern : Bouncer()
    }

    /** Čaká najviac [ms] na klávesnicu, pole hesla alebo vzor v oknách SystemUI (zakaždým čerstvé uzly). */
    private fun findBouncer(service: AccessibilityService, ms: Long, t: Trace): Bouncer? {
        val end = SystemClock.uptimeMillis() + ms
        // Pole hesla bez klávesnice musí vydržať aspoň 1 s (pri PIN sa klávesnica môže ešte len rozbaľovať).
        var fieldSince = 0L
        while (true) {
            keepAwake(service, t)
            val nodes = systemUiNodes(service)
            if (nodes.any { isPatternNode(it) }) return Bouncer.Pattern
            val keys = HashMap<Int, AccessibilityNodeInfo>()
            for (d in 0..9) digitKey(nodes, d)?.let { keys[d] = it }
            // Celá klávesnica: všetkých 10 číslic na rôznych miestach (nie náhodné čísla z notifikácií).
            if (keys.size == 10 && keys.values.map { centerOf(it) }.distinct().size == 10) return Bouncer.Keypad(keys)
            val now = SystemClock.uptimeMillis()
            val field = if (keys.isEmpty()) {
                nodes.filter { it.isVisibleToUser && (it.isEditable || it.isPassword) }
                    .let { f -> f.firstOrNull { it.isFocused } ?: f.firstOrNull() }
            } else {
                null
            }
            if (field == null) {
                fieldSince = 0L
            } else if (fieldSince == 0L) {
                fieldSince = now
            } else if (now - fieldSince >= 1_000L) {
                return Bouncer.Password(field)
            }
            if (now >= end && fieldSince == 0L) return null
            if (now >= end + 1_500L) return null
            Thread.sleep(POLL_MS)
        }
    }

    private fun systemUiRoots(service: AccessibilityService): List<AccessibilityNodeInfo> {
        val roots = ArrayList<AccessibilityNodeInfo>()
        try {
            for (w in service.windows) {
                val r = try {
                    w.root
                } catch (e: Exception) {
                    null
                } ?: continue
                if (r.packageName?.toString() == SYSTEMUI) roots.add(r)
            }
            if (roots.isEmpty()) {
                service.rootInActiveWindow?.takeIf { it.packageName?.toString() == SYSTEMUI }?.let { roots.add(it) }
            }
        } catch (e: Exception) {
            return emptyList()
        }
        return roots
    }

    private fun systemUiNodes(service: AccessibilityService): List<AccessibilityNodeInfo> {
        val roots = systemUiRoots(service)
        if (roots.isEmpty()) return emptyList()
        return try {
            Nodes.collect(roots)
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun isPatternNode(n: AccessibilityNodeInfo): Boolean =
        n.isVisibleToUser && (
            n.className?.toString()?.contains("LockPatternView") == true ||
                n.viewIdResourceName?.contains("lockPattern", ignoreCase = true) == true
            )

    /** Kláves číslice [d]: viewId končiaci na key0..key9, inak text/popis presne „d“ alebo „d ABC“ / „d,…“. */
    private fun digitKey(nodes: List<AccessibilityNodeInfo>, d: Int): AccessibilityNodeInfo? {
        val visible = nodes.filter { it.isVisibleToUser && !Nodes.bounds(it).isEmpty }
        visible.firstOrNull { it.viewIdResourceName?.endsWith(":id/key$d") == true }?.let { return it }
        val ds = d.toString()
        visible.firstOrNull { n -> listOfNotNull(Nodes.ownText(n), Nodes.ownDesc(n)).any { it == ds } }?.let { return it }
        return visible.firstOrNull { n ->
            listOfNotNull(Nodes.ownText(n), Nodes.ownDesc(n)).any { l -> l.length > 1 && l.startsWith(ds) && (l[1] == ' ' || l[1] == ',') }
        }
    }

    private fun centerOf(n: AccessibilityNodeInfo): Pair<Int, Int> {
        val r = Nodes.bounds(n)
        return r.centerX() to r.centerY()
    }

    // ------------------------------------------------------------------
    // Zadanie (jediný pokus)
    // ------------------------------------------------------------------

    private fun enterPin(service: AccessibilityService, keypad: Bouncer.Keypad, pin: CharArray): Result {
        // Všetky potrebné číslice musia byť na klávesnici PRED prvým ťukom (inak nič nezadať).
        for (c in pin) {
            if (c !in '0'..'9') return Result.NO_KEYPAD
            if (keypad.keys[c - '0'] == null) return Result.NO_KEYPAD
        }
        for (c in pin) {
            val node = keypad.keys[c - '0'] ?: return Result.WRONG // nemôže nastať (overené vyššie)
            if (!press(service, node)) {
                // Ťuk sa nedal poslať - pokus sa už začal, neopakuje sa.
                return if (waitUnlocked(service)) Result.UNLOCKED else Result.WRONG
            }
            Thread.sleep(180)
        }
        // Niektoré Samsungy potvrdia PIN samy; OK sa stlačí, len keď je telefón stále zamknutý.
        if (waitUnlocked(service, 900L)) return Result.UNLOCKED
        findEnter(systemUiNodes(service))?.let { press(service, it) }
        return if (waitUnlocked(service)) Result.UNLOCKED else Result.WRONG
    }

    private fun enterPassword(service: AccessibilityService, b: Bouncer.Password, pin: CharArray): Result {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, CharBuffer.wrap(pin))
        }
        val set = try {
            b.field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (e: Exception) {
            false
        }
        args.clear()
        if (!set) return Result.NO_KEYPAD // nič sa nevložilo
        Thread.sleep(300)
        var submitted = false
        if (Build.VERSION.SDK_INT >= 30) {
            submitted = try {
                b.field.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } catch (e: Exception) {
                false
            }
        }
        if (!submitted) {
            val enter = findEnter(systemUiNodes(service))
            if (enter == null) {
                // Heslo sa neodoslalo -> pole sa vyprázdni, nie je to pokus.
                try {
                    b.field.performAction(
                        AccessibilityNodeInfo.ACTION_SET_TEXT,
                        Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "") },
                    )
                } catch (e: Exception) {
                }
                return Result.NO_KEYPAD
            }
            press(service, enter)
        }
        return if (waitUnlocked(service)) Result.UNLOCKED else Result.WRONG
    }

    private fun findEnter(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        val visible = nodes.filter { it.isVisibleToUser }
        visible.firstOrNull { it.viewIdResourceName?.endsWith(":id/key_enter") == true }?.let { return it }
        return visible.firstOrNull { n ->
            listOfNotNull(Nodes.ownText(n), Nodes.ownDesc(n)).any { l -> ENTER_LABELS.any { it.equals(l, ignoreCase = true) } }
        }
    }

    private fun waitUnlocked(ctx: Context, ms: Long = UNLOCK_WAIT_MS): Boolean {
        val end = SystemClock.uptimeMillis() + ms
        while (SystemClock.uptimeMillis() < end) {
            if (!isLocked(ctx)) return true
            Thread.sleep(POLL_MS)
        }
        return !isLocked(ctx)
    }

    // ------------------------------------------------------------------
    // Diagnostika pri NO_KEYPAD (len identifikátory, triedy a počty)
    // ------------------------------------------------------------------

    private fun describe(service: AccessibilityService, t: Trace): String {
        val wins = try {
            service.windows ?: emptyList()
        } catch (e: Exception) {
            emptyList<AccessibilityWindowInfo>()
        }
        val winParts = wins.take(8).map { w ->
            val pkg = try {
                w.root?.packageName?.toString()
            } catch (e: Exception) {
                null
            } ?: "?"
            "${pkg.removePrefix("com.")}/${winType(w.type)}"
        }
        val roots = systemUiRoots(service)
        val nodes = systemUiNodes(service)
        val visible = nodes.filter { it.isVisibleToUser }
        val digits = (0..9).count { digitKey(nodes, it) != null }
        val fields = visible.count { it.isEditable || it.isPassword }
        val ids = visible.mapNotNull { n -> n.viewIdResourceName?.substringAfter(":id/")?.takeIf { it.isNotBlank() } }
            .distinct()
            .sortedBy { if (DIAG_ID_HINT.containsMatchIn(it)) 0 else 1 }
            .take(12)
            .map { it.take(24) }
        val pm = service.getSystemService(PowerManager::class.java)
        val sb = StringBuilder("Diag:")
        sb.append(" okná ").append(wins.size).append(" [").append(winParts.joinToString(", ")).append("]")
        sb.append("; SystemUI ").append(if (roots.isEmpty()) "nie" else "áno")
        sb.append(if (t.readyMs >= 0) " (o ${t.readyMs} ms)" else " (nedočkal sa)")
        sb.append("; uzly ").append(nodes.size).append(" (viditeľné ").append(visible.size).append(")")
        sb.append("; číslice ").append(digits).append("/10")
        sb.append("; polia ").append(fields)
        sb.append("; id: ").append(if (ids.isEmpty()) "-" else ids.joinToString(","))
        sb.append("; cesta: ").append(t.path)
        sb.append("; gestá: ").append(if (t.gestures.isEmpty()) "-" else t.gestures.joinToString(","))
        sb.append("; ochrana: ").append(
            when {
                !t.guardSeen -> "nie"
                t.guard == "neodstránená" -> "áno, neodstránená (ťahy " + t.guardLog.joinToString(",") + ")"
                else -> "áno, " + t.guard
            }
        )
        if (t.guardSeen && guardNodes(service).isNotEmpty()) sb.append(", stále na obrazovke")
        sb.append("; dismiss: ").append(BouncerActivity.state)
        sb.append("; priblíženie: ").append(proximity(service))
        sb.append("; obrazovka ").append(if (pm.isInteractive) "zap" else "vyp")
        if (t.rewakes > 0) sb.append(" (znova rozsvietená ${t.rewakes}×)")
        sb.append(", zamknuté ").append(if (isLocked(service)) "áno" else "nie")
        return sb.toString()
    }

    private fun winType(type: Int): String = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "app"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "ime"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "sys"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "a11y"
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "div"
        6 -> "zoom" // TYPE_MAGNIFICATION_OVERLAY (API 33)
        else -> type.toString()
    }

    /** Jedno čítanie senzora priblíženia (najviac 1,5 s): zakrytý / odkrytý / bez senzora / bez údaja. */
    private fun proximity(ctx: Context): String {
        val sm = ctx.getSystemService(SensorManager::class.java) ?: return "bez senzora"
        val sensor = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY) ?: return "bez senzora"
        val value = FloatArray(1)
        val got = CountDownLatch(1)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                val v = event?.values ?: return
                if (v.isEmpty() || got.count == 0L) return
                value[0] = v[0]
                got.countDown()
            }

            override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
        }
        return try {
            if (!sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL, main)) {
                "nedostupné"
            } else if (!got.await(1_500L, TimeUnit.MILLISECONDS)) {
                "bez údaja"
            } else if (value[0] < sensor.maximumRange) {
                "zakrytý"
            } else {
                "odkrytý"
            }
        } catch (e: Exception) {
            "chyba"
        } finally {
            try {
                sm.unregisterListener(listener)
            } catch (e: Exception) {
            }
        }
    }

    // ------------------------------------------------------------------
    // Gestá
    // ------------------------------------------------------------------

    private const val G_OK = "ok"

    /** ACTION_CLICK na kláves (alebo klikateľného predka), inak ťuk gestom do jeho stredu. */
    private fun press(service: AccessibilityService, node: AccessibilityNodeInfo): Boolean {
        val target = Nodes.clickableAncestor(node, 2) ?: node
        val clicked = try {
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (e: Exception) {
            false
        }
        if (clicked) return true
        val r = Nodes.bounds(node)
        if (r.isEmpty) return false
        return gesture(service, Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }, 60L) == G_OK
    }

    /** Potiahnutie nahor; [slow] = dlhšie (85 % → 15 %) a pomalšie (700 ms). Výsledok gesta ide do [t]. */
    private fun swipeUp(service: AccessibilityService, t: Trace?, slow: Boolean) {
        val size = Nodes.screenSize(service)
        val x = size.x / 2f
        val status = gesture(service, Path().apply {
            moveTo(x, size.y * (if (slow) 0.85f else 0.80f))
            lineTo(x, size.y * (if (slow) 0.15f else 0.30f))
        }, if (slow) 700L else 250L)
        t?.gestures?.add(status)
        Thread.sleep(if (slow) 800L else 500L)
    }

    /** Vráti „ok“ (onCompleted), „zrušené“ (onCancelled), „neodoslané“, „bez odpovede“ alebo „chyba“. */
    private fun gesture(service: AccessibilityService, path: Path, ms: Long): String {
        val description = try {
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
        } catch (e: Exception) {
            return "chyba"
        }
        val done = CountDownLatch(1)
        val status = AtomicReference("bez odpovede")
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                status.set(G_OK)
                done.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                status.set("zrušené")
                done.countDown()
            }
        }
        val dispatchedFlag = AtomicBoolean(true)
        main.post {
            val dispatched = try {
                service.dispatchGesture(description, callback, null)
            } catch (e: Exception) {
                false
            }
            if (!dispatched) {
                dispatchedFlag.set(false)
                done.countDown()
            }
        }
        done.await(ms + 3_000L, TimeUnit.MILLISECONDS)
        return if (!dispatchedFlag.get()) "neodoslané" else status.get()
    }
}

/**
 * Záloha rozsvietenia: priehľadná aktivita s „turnScreenOn“ (nič neukazuje, nezobrazí sa nad zámkom) sa po chvíli
 * sama zavrie. Spúšťa ju len [Unlock.wake], keď wake lock obrazovku nerozsvietil.
 */
class WakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 27) {
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        Handler(Looper.getMainLooper()).postDelayed({ if (!isFinishing) finish() }, 1_500L)
    }
}

/**
 * Vyvolanie klávesnice zámku bez dotyku: priehľadná aktivita nad zámkom (nič neukazuje) zavolá
 * [KeyguardManager.requestDismissKeyguard] a systém ukáže PIN klávesnicu sám. Nie je to pokus o PIN.
 * Vždy sa zavrie: po výsledku (úspech / zrušené / chyba), po [LIFETIME_MS] alebo cez [close] na konci odomykania.
 * Keď sa nič nezadá, telefón ostane zamknutý.
 */
class BouncerActivity : Activity() {
    companion object {
        private const val LIFETIME_MS = 45_000L

        /** Stav posledného vyvolania (pre diagnostiku): nespustené, spúšťa sa, vznikla, požiadané, úspech… */
        @Volatile
        var state: String = "nespustené"
            private set

        /** False = aktivita sa má hneď zavrieť (aj keď vznikne neskoro). */
        @Volatile
        private var wanted = false

        @Volatile
        private var current: WeakReference<BouncerActivity>? = null

        private val main = Handler(Looper.getMainLooper())

        /** Spustí aktivitu z kontextu služby dostupnosti. False = nedala sa spustiť. */
        fun start(ctx: Context): Boolean {
            wanted = true
            state = "spúšťa sa"
            return try {
                ctx.startActivity(
                    Intent(ctx, BouncerActivity::class.java).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or
                            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                    )
                )
                true
            } catch (e: Exception) {
                wanted = false
                state = "nespustené (${e.javaClass.simpleName})"
                false
            }
        }

        fun reset() {
            state = "nespustené"
        }

        /** Zavrie aktivitu (ak ešte je); volá sa vždy na konci odomykania. */
        fun close() {
            wanted = false
            main.post { current?.get()?.let { if (!it.isFinishing) it.finish() } }
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private var requested = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!wanted) {
            finish()
            return
        }
        current = WeakReference(this)
        state = "vznikla"
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        handler.postDelayed({
            if (state == "vznikla" || state == "požiadané") state = "limit"
            done()
        }, LIFETIME_MS)
    }

    override fun onResume() {
        super.onResume()
        if (requested || isFinishing) return
        requested = true
        // Až keď je okno viditeľné (inak systém vráti onDismissError).
        handler.postDelayed({ request() }, 200L)
    }

    private fun request() {
        if (isFinishing || !wanted) return
        try {
            getSystemService(KeyguardManager::class.java).requestDismissKeyguard(
                this,
                object : KeyguardManager.KeyguardDismissCallback() {
                    override fun onDismissSucceeded() {
                        state = "úspech"
                        done()
                    }

                    override fun onDismissCancelled() {
                        state = "zrušené"
                        done()
                    }

                    override fun onDismissError() {
                        state = "chyba"
                        done()
                    }
                },
            )
            if (state == "vznikla") state = "požiadané"
        } catch (e: Exception) {
            state = "výnimka ${e.javaClass.simpleName}"
            done()
        }
    }

    private fun done() {
        runOnUiThread { if (!isFinishing) finish() }
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        if (current?.get() === this) current = null
        super.onDestroy()
    }
}
