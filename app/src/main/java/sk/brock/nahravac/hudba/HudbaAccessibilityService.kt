package sk.brock.nahravac.hudba

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent

/** Služba dostupnosti druhého nahrávača. Zapína ju používateľ; každých 5 minút sa pozrie, či je čo nahrať. */
class HudbaAccessibilityService : AccessibilityService() {
    companion object {
        @Volatile
        var instance: HudbaAccessibilityService? = null

        private const val TICK_MS = 5 * 60_000L
        private val WATCHED = setOf(
            "com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.zhiliaoapp.musically.go",
            "com.google.android.youtube", "com.instagram.android", "com.android.chrome",
        )
    }

    @Volatile
    var stopRequested = false

    @Volatile
    private var busy = false

    @Volatile
    private var lastForeign = 0L

    private var thread: HandlerThread? = null
    private var worker: Handler? = null
    private var overlay: Overlay? = null
    private var runner: Runner? = null

    private val tick = object : Runnable {
        override fun run() {
            execute(Command.Auto)
            worker?.postDelayed(this, TICK_MS)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        shutDown()
        instance = this
        val t = HandlerThread("hudba")
        t.start()
        val h = Handler(t.looper)
        val o = Overlay(this) { stopRequested = true }
        thread = t
        worker = h
        overlay = o
        runner = Runner(this, o)
        h.postDelayed(tick, 60_000L)
        RunLog.i(this, "služba zapnutá, verzia ${BuildConfig.VERSION_NAME}")
    }

    fun isBusy(): Boolean = busy

    fun submit(command: Command): Boolean = worker?.post { execute(command) } ?: false

    private fun execute(command: Command) {
        // Po opätovnom pripojení služby môže ešte dobiehať práca zo starého vlákna: dve naraz nikdy.
        if (busy) return
        busy = true
        stopRequested = false
        try {
            runner?.execute(command)
        } finally {
            busy = false
        }
    }

    /** Ako dlho neprišla udalosť zo sledovaných appiek (mimo našich behov), null = ešte žiadna. */
    fun quietMs(): Long? = lastForeign.takeIf { it > 0 }?.let { SystemClock.elapsedRealtime() - it }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (busy) return
        val from = event?.packageName?.toString() ?: return
        if (from in WATCHED) lastForeign = SystemClock.elapsedRealtime()
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: Intent?): Boolean {
        shutDown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutDown()
        super.onDestroy()
    }

    private fun shutDown() {
        stopRequested = true
        worker?.removeCallbacksAndMessages(null)
        thread?.quitSafely()
        overlay?.destroy()
        thread = null
        worker = null
        overlay = null
        runner = null
        instance = null
        // stopRequested ostáva zapnuté, aby si ho všimol bežiaci krok; nový beh si ho zruší v execute().
    }
}
