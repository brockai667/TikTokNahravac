package sk.brock.nahravac.hudba

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Malá karta nad ostatnými appkami: čo sa práve deje a tlačidlo Stop. Počas gesta ho neprekáža. */
class Overlay(private val service: AccessibilityService, private val onStop: () -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    private val wm = service.getSystemService(WindowManager::class.java)
    private var card: LinearLayout? = null
    private var status: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private val hideTask = Runnable { remove() }

    /** Po vypnutí služby sa karta už neukáže, ani keď dobieha staré vlákno. Len hlavné vlákno. */
    private var destroyed = false

    fun show(text: String) {
        main.post {
            main.removeCallbacks(hideTask)
            ensureCard()
            status?.text = text
        }
    }

    fun hideAfter(ms: Long) {
        main.post {
            main.removeCallbacks(hideTask)
            main.postDelayed(hideTask, ms)
        }
    }

    fun destroy() {
        main.post {
            destroyed = true
            remove()
        }
    }

    private fun remove() {
        card?.let {
            try {
                wm.removeView(it)
            } catch (e: Exception) {
            }
        }
        card = null
        status = null
        params = null
    }

    private fun dp(v: Int): Int = (v * service.resources.displayMetrics.density).toInt()

    private fun ensureCard() {
        if (destroyed || card != null) return
        val themed = ContextThemeWrapper(service, android.R.style.Theme_DeviceDefault)
        val c = LinearLayout(themed)
        c.orientation = LinearLayout.VERTICAL
        c.setPadding(dp(10), dp(8), dp(10), dp(8))
        c.background = GradientDrawable().apply {
            setColor(0xD9202020.toInt())
            cornerRadius = dp(12).toFloat()
        }
        val t = TextView(themed)
        t.setTextColor(Color.WHITE)
        t.textSize = 13f
        t.maxWidth = service.resources.displayMetrics.widthPixels * 55 / 100
        val stop = Button(themed)
        stop.text = "Stop"
        stop.setOnClickListener { onStop() }
        c.addView(t)
        c.addView(stop)
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        )
        lp.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        lp.x = dp(4)
        try {
            wm.addView(c, lp)
            card = c
            status = t
            params = lp
        } catch (e: Exception) {
            RunLog.i(service, "kartu nad appkami sa nedá zobraziť: ${e.message}")
        }
    }

    /** Počas gesta: karta neprijíma dotyky a keď leží pod bodom gesta, je priehľadná. */
    fun setPassThrough(on: Boolean, x: Float = -1f, y: Float = -1f) {
        runSync {
            val c = card
            val lp = params
            if (c != null && lp != null) {
                lp.flags = if (on) {
                    lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                } else {
                    lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                }
                lp.alpha = if (on && contains(c, x, y)) 0f else 1f
                try {
                    wm.updateViewLayout(c, lp)
                } catch (e: Exception) {
                }
            }
        }
    }

    private fun contains(v: View, x: Float, y: Float): Boolean {
        val at = IntArray(2)
        v.getLocationOnScreen(at)
        return x >= at[0] && x <= at[0] + v.width && y >= at[1] && y <= at[1] + v.height
    }

    private fun runSync(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
            return
        }
        val done = CountDownLatch(1)
        main.post {
            try {
                block()
            } finally {
                done.countDown()
            }
        }
        try {
            done.await(1, TimeUnit.SECONDS)
        } catch (e: InterruptedException) {
        }
    }
}
