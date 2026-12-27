package sk.brock.nahravac.hudba

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock

/** Rozsvietenie obrazovky na čas behu. Zámok appka nikdy neodomyká. */
object Wake {
    private const val MAX_MS = 25 * 60_000L
    private var lock: PowerManager.WakeLock? = null

    /** Zhasnutá obrazovka so zabezpečeným zámkom, alebo zamknutý telefón = nedá sa. */
    fun locked(ctx: Context): Boolean {
        val pm = ctx.getSystemService(PowerManager::class.java)
        val km = ctx.getSystemService(KeyguardManager::class.java)
        return if (pm.isInteractive) km.isKeyguardLocked else km.isDeviceSecure
    }

    @Suppress("DEPRECATION")
    fun on(ctx: Context): Boolean {
        val pm = ctx.getSystemService(PowerManager::class.java)
        off()
        val l = pm.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE,
            "nahravachudba:beh",
        )
        l.acquire(MAX_MS)
        lock = l
        var waited = 0
        while (!pm.isInteractive && waited < 5_000) {
            SystemClock.sleep(250)
            waited += 250
        }
        if (waited > 0) SystemClock.sleep(1_500)
        return pm.isInteractive && !ctx.getSystemService(KeyguardManager::class.java).isKeyguardLocked
    }

    fun off() {
        try {
            lock?.let { if (it.isHeld) it.release() }
        } catch (e: Exception) {
        }
        lock = null
    }
}
