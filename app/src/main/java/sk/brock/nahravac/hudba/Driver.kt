package sk.brock.nahravac.hudba

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import sk.brock.nahravac.hudba.logic.Labels
import sk.brock.nahravac.hudba.logic.ScreenText
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Beh sa musí zastaviť: tlačidlo Stop, časový limit alebo iná appka v popredí. */
class StopRun(message: String) : Exception(message)

/** Krok sa nepodaril; obrazovka nie je taká, akú čakáme. */
class FlowFail(message: String) : Exception(message)

enum class Tap { DRY, TAPPED, BLOCKED }

/** Gestá, hľadanie prvkov a čakanie. Všetko beží na pracovnom vlákne služby. */
class Driver(val service: HudbaAccessibilityService, private val overlay: Overlay) {
    private val main = Handler(Looper.getMainLooper())
    val screen = Nodes.screenSize(service)

    /** Balík appky, v ktorej práve pracujeme. */
    var pkg = ""
    var deadline = Long.MAX_VALUE

    fun log(message: String) = RunLog.i(service, message)

    fun status(message: String) {
        log(message)
        overlay.show(message)
    }

    fun check() {
        if (service.stopRequested) throw StopRun("zastavené tlačidlom Stop")
        if (SystemClock.elapsedRealtime() > deadline) throw StopRun("beh trval viac než 10 minút")
    }

    /** Beží práve pôvodný nahrávač (klipy)? Používa tie isté appky, takže samotný názov balíka v popredí nestačí. */
    fun neighbourRunning(): Boolean = Nodes.cardOf(service, NEIGHBOUR)

    private fun checkNeighbour() {
        if (neighbourRunning()) throw StopRun("beží pôvodný nahrávač, uvoľňujem mu obrazovku")
    }

    fun sleep(ms: Long) {
        var left = ms
        while (left > 0) {
            check()
            val slice = minOf(left, 100L)
            SystemClock.sleep(slice)
            left -= slice
        }
    }

    fun <T> poll(timeoutMs: Long, find: () -> T?): T? {
        val end = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            check()
            val found = find()
            if (found != null) return found
            if (SystemClock.elapsedRealtime() >= end) return null
            sleep(500)
        }
    }

    // --- čítanie ---

    fun nodes(): List<AccessibilityNodeInfo> = Nodes.appNodes(service, pkg)

    fun onScreen(node: AccessibilityNodeInfo): Boolean {
        // Pri TikToku aj pôvodný nahrávač berie len uzly viditeľné pre používateľa; IG a YouTube len podľa hraníc.
        if ((pkg.contains("musically") || pkg.contains("trill")) && !node.isVisibleToUser) return false
        val r = Nodes.bounds(node)
        return !r.isEmpty && Rect.intersects(r, Rect(0, 0, screen.x, screen.y))
    }

    /** Prvky s textom alebo popisom (a vstupné polia) spolu s uzlom. */
    fun texts(): List<Pair<ScreenText, AccessibilityNodeInfo>> = nodes()
        .filter { (it.text != null || it.contentDescription != null || it.isEditable) && onScreen(it) }
        .map { Nodes.screenText(it) to it }

    /** Prvý viditeľný uzol, ktorého text alebo popis je presne niektorý zo [labels]. Zakázané texty nikdy. */
    fun find(labels: List<String>): AccessibilityNodeInfo? {
        val visible = nodes().filter { onScreen(it) }
        for (label in labels) {
            if (Labels.forbidden(label)) continue
            visible.firstOrNull { n ->
                n.text?.toString()?.trim().equals(label, ignoreCase = true) ||
                    n.contentDescription?.toString()?.trim().equals(label, ignoreCase = true)
            }?.let { return it }
        }
        return null
    }

    /** Viditeľný uzol, ktorý obsahuje [part]. Vstupné polia (náš názov a popis) len s [editable]. */
    fun contains(part: String, editable: Boolean = false): AccessibilityNodeInfo? = nodes().firstOrNull { n ->
        onScreen(n) && (editable || !n.isEditable) && !Labels.forbidden(Nodes.label(n)) &&
            (n.text?.toString()?.contains(part, ignoreCase = true) == true ||
                n.contentDescription?.toString()?.contains(part, ignoreCase = true) == true)
    }

    fun byId(suffix: String): AccessibilityNodeInfo? =
        nodes().firstOrNull { onScreen(it) && it.viewIdResourceName?.endsWith(suffix) == true }

    /** Najväčšie viditeľné vstupné pole. */
    fun editable(): AccessibilityNodeInfo? = nodes()
        .filter { onScreen(it) && it.isEditable }
        .maxByOrNull { Nodes.bounds(it).let { r -> r.width() * r.height() } }

    fun front(): String? = Nodes.frontPackage(service)

    fun keyboardShown(): Boolean = try {
        service.windows.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
    } catch (e: Exception) {
        false
    }

    /** Pred každým dotykom: v popredí musí byť naša cieľová appka. */
    private fun guardFront() {
        check()
        checkNeighbour()
        var f = front()
        if (f == null || f == pkg) return
        SystemClock.sleep(700)
        f = front()
        if (f != null && f != pkg) throw StopRun("v popredí je iná appka: $f")
    }

    // --- dotyky ---

    /** Dotyk na stred uzla; uzol mimo obrazovky dostane ACTION_CLICK. */
    fun tap(node: AccessibilityNodeInfo) {
        if (Labels.forbidden(Nodes.label(node))) throw FlowFail("na „${Nodes.label(node)}“ sa neťuká")
        val r = Nodes.bounds(node)
        if (r.intersect(0, 0, screen.x, screen.y)) {
            tapAt(r.centerX(), r.centerY())
        } else {
            click(node)
        }
    }

    /** ACTION_CLICK na klikateľnom predkovi, inak dotyk. */
    fun click(node: AccessibilityNodeInfo) {
        guardFront()
        if (Labels.forbidden(Nodes.label(node))) throw FlowFail("na „${Nodes.label(node)}“ sa neťuká")
        val target = Nodes.clickableAncestor(node)
        if (target != null && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return
        val r = Nodes.bounds(node)
        if (r.intersect(0, 0, screen.x, screen.y)) tapAt(r.centerX(), r.centerY())
    }

    /** Je pod bodom prvok, na ktorý sa nesmie ťuknúť? (Veľké plochy cez štvrtinu obrazovky sa nerátajú.) */
    private fun forbiddenAt(x: Int, y: Int): Boolean = nodes().any { n ->
        val r = Nodes.bounds(n)
        r.contains(x, y) && r.height() < screen.y / 4 && Labels.forbidden(Nodes.label(n))
    }

    fun tapAt(x: Int, y: Int, ms: Long = 50L) {
        guardFront()
        if (forbiddenAt(x, y)) throw FlowFail("na mieste ($x, $y) je zakázané tlačidlo")
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        gesture(path, ms, x.toFloat(), y.toFloat())
    }

    fun tapRel(x: Double, y: Double) = tapAt((screen.x * x).toInt(), (screen.y * y).toInt())

    fun longPress(node: AccessibilityNodeInfo) {
        guardFront()
        if (node.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)) return
        val r = Nodes.bounds(node)
        tapAt(r.centerX(), r.centerY(), 900L)
    }

    /** Posun zoznamu nahor v dolnej polovici obrazovky. */
    fun scrollUp() {
        guardFront()
        val x = screen.x / 2f
        val path = Path().apply {
            moveTo(x, screen.y * 0.80f)
            lineTo(x, screen.y * 0.55f)
        }
        gesture(path, 400L, x, screen.y * 0.80f)
        sleep(1200)
    }

    private fun gesture(path: Path, ms: Long, x: Float, y: Float) {
        overlay.setPassThrough(true, x, y)
        try {
            SystemClock.sleep(50)
            val done = CountDownLatch(1)
            var ok = false
            main.post {
                val g = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0L, ms))
                    .build()
                val sent = service.dispatchGesture(
                    g,
                    object : AccessibilityService.GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) {
                            ok = true
                            done.countDown()
                        }

                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            done.countDown()
                        }
                    },
                    null,
                )
                if (!sent) done.countDown()
            }
            done.await(ms + 3000, TimeUnit.MILLISECONDS)
            if (!ok) log("dotyk sa nevykonal (${x.toInt()}, ${y.toInt()})")
        } finally {
            overlay.setPassThrough(false)
        }
    }

    fun back(wait: Long = 1000) {
        check()
        checkNeighbour()
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        sleep(wait)
    }

    /** Domov, ale len z našej cieľovej appky: cudziu appku ani beh pôvodného nahrávača neprerušíme. */
    fun home() {
        val f = front()
        if ((f != null && f != pkg) || neighbourRunning()) return
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        SystemClock.sleep(1500)
    }

    // --- text a appky ---

    fun setText(node: AccessibilityNodeInfo, text: String) {
        check()
        node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) return
        try {
            service.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("popis", text))
        } catch (e: Exception) {
        }
        node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
    }

    /** Enter na klávesnici (Android 11+). */
    fun enter(node: AccessibilityNodeInfo) {
        if (Build.VERSION.SDK_INT >= 30) {
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
    }

    fun launch(target: String) {
        pkg = target
        val intent = service.packageManager.getLaunchIntentForPackage(target)
            ?: throw FlowFail("appka $target nie je nainštalovaná")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        start(intent)
    }

    fun start(intent: Intent) {
        check()
        checkNeighbour()
        try {
            service.startActivity(intent)
        } catch (e: Exception) {
            throw FlowFail("appka sa nedá otvoriť: ${e.message}")
        }
        sleep(2500)
        if (poll(10_000) { nodes().takeIf { it.isNotEmpty() } } == null) {
            Nodes.reload(service)
            if (nodes().isEmpty()) throw FlowFail("appka $pkg sa neukázala")
        }
    }

    /**
     * Jediné miesto, odkiaľ sa ťuká na tlačidlo, ktoré niečo zverejní. Kontroly bežia aj v skúške (inak by
     * „dry_ok“ nič neznamenalo), ale skúška nikdy neťukne. [markSent] zapíše odoslanie skôr, než sa ťukne.
     * [gesture] = dotyk prstom (overené pri TikToku), inak ACTION_CLICK (overené pri Instagrame a YouTube).
     */
    fun finalTap(
        what: String,
        gesture: Boolean,
        isDry: () -> Boolean,
        button: () -> AccessibilityNodeInfo?,
        problem: () -> String?,
        markSent: () -> Boolean,
    ): Tap {
        check()
        checkNeighbour()
        if (button() == null) return blocked("tlačidlo $what nevidno")
        if (front() != pkg) return blocked("v popredí nie je cieľová appka")
        val wrong = problem()
        if (wrong != null) return blocked(wrong)
        // Tlačidlo sa hľadá znova: kým bežali kontroly, obrazovka sa mohla posunúť.
        val node = button() ?: return blocked("tlačidlo $what zmizlo")
        val r = Nodes.bounds(node)
        if (!r.intersect(0, 0, screen.x, screen.y)) return blocked("tlačidlo $what je mimo obrazovky")
        if (forbiddenAt(r.centerX(), r.centerY())) return blocked("na mieste $what je zakázané tlačidlo")
        if (isDry()) {
            status("Skúšobný režim: všetko sedí, „$what“ sa neťuká")
            RunLog.screenshot(service, "skuska")
            return Tap.DRY
        }
        check()
        if (!markSent()) return blocked("odoslanie sa nedá zapísať do pamäte")
        status("Ťukám „$what“")
        if (gesture) {
            tapAt(r.centerX(), r.centerY())
        } else {
            val target = Nodes.clickableAncestor(node)
            if (target == null || !target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) tapAt(r.centerX(), r.centerY())
        }
        return Tap.TAPPED
    }

    private fun blocked(reason: String): Tap {
        log("odoslanie zastavené: $reason")
        return Tap.BLOCKED
    }

    companion object {
        /** Balík pôvodného nahrávača (klipy aj hlavný); len čítame, či beží. */
        const val NEIGHBOUR = "sk.brock.nahravac"
    }
}
