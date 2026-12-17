package sk.brock.nahravac

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import java.nio.CharBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Nočné rozsvietenie a odomknutie telefónu (len pre [NightRun]). Volať mimo hlavného vlákna.
 *
 * TVRDÉ PRAVIDLO: najviac JEDEN pokus o PIN za beh. Kým sa nezadá prvá číslica, overí sa, že na obrazovke je celá
 * klávesnica (všetkých 10 číslic); inak sa odíde bez jediného ťuku (to nie je zlý PIN). Zámok obrazovky sa nikdy
 * neukladá do diagnostiky ani do logu a PIN sa nikde nevypisuje.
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

    private val ENTER_LABELS = listOf("OK", "Enter", "Done", "Hotovo", "Potvrdiť", "Zadať", "Pokračovať")

    private val main = Handler(Looper.getMainLooper())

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
     * Odomkne zamknutý telefón PINom [pin] (pole nemení - vynuluje ho volajúci). Postup: potiahnutie nahor →
     * čakanie na klávesnicu SystemUI → kontrola, že sú tam všetky číslice → číslice (ACTION_CLICK, inak ťuk) →
     * OK/Enter, len ak je telefón stále zamknutý. Heslo s písmenami: ACTION_SET_TEXT + Enter. Vzor: nepodporované.
     */
    fun unlock(service: AccessibilityService, pin: CharArray?): Result {
        val pm = service.getSystemService(PowerManager::class.java)
        if (!pm.isInteractive) return Result.SCREEN_OFF
        if (!isLocked(service)) return Result.NOT_LOCKED
        if (!keyguard(service).isDeviceSecure) {
            // Zámok bez PINu (potiahnutie): stačí gesto.
            swipeUp(service)
            return if (waitUnlocked(service)) Result.NOT_LOCKED else Result.NO_KEYPAD
        }
        if (pin == null || pin.isEmpty()) return Result.NO_PIN

        // Bouncer (klávesnica) - najviac 2 potiahnutia; potiahnutie nie je pokus o PIN.
        var bouncer: Bouncer? = null
        for (swipe in 1..2) {
            bouncer = findBouncer(service, if (swipe == 1) 600L else 0L)
            if (bouncer != null) break
            if (!isLocked(service)) return Result.NOT_LOCKED
            swipeUp(service)
            bouncer = findBouncer(service, KEYPAD_WAIT_MS)
            if (bouncer != null) break
        }
        if (!isLocked(service)) return Result.NOT_LOCKED
        return when (val b = bouncer) {
            null -> Result.NO_KEYPAD
            is Bouncer.Pattern -> Result.PATTERN
            is Bouncer.Keypad -> enterPin(service, b, pin)
            is Bouncer.Password -> enterPassword(service, b, pin)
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
    private fun findBouncer(service: AccessibilityService, ms: Long): Bouncer? {
        val end = SystemClock.uptimeMillis() + ms
        // Pole hesla bez klávesnice musí vydržať aspoň 1 s (pri PIN sa klávesnica môže ešte len rozbaľovať).
        var fieldSince = 0L
        while (true) {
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

    private fun systemUiNodes(service: AccessibilityService): List<AccessibilityNodeInfo> {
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
    // Gestá
    // ------------------------------------------------------------------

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
        return gesture(service, Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }, 60L)
    }

    private fun swipeUp(service: AccessibilityService) {
        val size = Nodes.screenSize(service)
        val x = size.x / 2f
        gesture(service, Path().apply {
            moveTo(x, size.y * 0.80f)
            lineTo(x, size.y * 0.30f)
        }, 250L)
        Thread.sleep(500)
    }

    private fun gesture(service: AccessibilityService, path: Path, ms: Long): Boolean {
        val description = try {
            GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, ms)).build()
        } catch (e: Exception) {
            return false
        }
        val done = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val callback = object : AccessibilityService.GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                ok.set(true)
                done.countDown()
            }

            override fun onCancelled(gestureDescription: GestureDescription?) {
                done.countDown()
            }
        }
        main.post {
            val dispatched = try {
                service.dispatchGesture(description, callback, null)
            } catch (e: Exception) {
                false
            }
            if (!dispatched) done.countDown()
        }
        done.await(ms + 3_000L, TimeUnit.MILLISECONDS)
        return ok.get()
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
