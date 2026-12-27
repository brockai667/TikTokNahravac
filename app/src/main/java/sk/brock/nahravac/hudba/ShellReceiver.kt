package sk.brock.nahravac.hudba

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import sk.brock.nahravac.hudba.logic.Net

/**
 * Príkazy len z adb (povolenie DUMP). Skúšobný režim sa odtiaľ vypnúť nedá, iba v appke.
 * adb shell am broadcast -a sk.brock.nahravac.hudba.PLAN -n sk.brock.nahravac.hudba/.ShellReceiver
 */
class ShellReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action?.removePrefix("sk.brock.nahravac.hudba.") ?: return
        val answer = handle(context, action, intent)
        RunLog.i(context, "adb $action: $answer")
        if (isOrderedBroadcast) resultData = answer
    }

    private fun handle(context: Context, action: String, intent: Intent): String {
        val store = Store(context)
        return when (action) {
            "AUTO_ON" -> {
                store.auto = true
                "automatika zapnutá"
            }
            "AUTO_OFF" -> {
                store.auto = false
                "automatika vypnutá"
            }
            "SET_FEED" -> {
                val url = intent.getStringExtra("url").orEmpty()
                if (url.startsWith("https://")) {
                    store.feedUrl = url
                    "adresa feedu uložená"
                } else {
                    "chýba --es url https://..."
                }
            }
            "PLAN" -> submit(Command.Plan)
            "RUN_NOW" -> submit(Command.Now)
            "SCREEN_LOG" -> submit(Command.ScreenLog)
            "SOUND_TEST" -> {
                val net = Net.of(intent.getStringExtra("platform"))
                val id = intent.getStringExtra("id")
                if (net == null || id.isNullOrBlank()) {
                    "chýba --es platform tiktok|instagram|youtube --es id <id videa>"
                } else {
                    submit(Command.SoundTest(net, id))
                }
            }
            else -> "neznámy príkaz"
        }
    }

    private fun submit(command: Command): String {
        val service = HudbaAccessibilityService.instance ?: return "služba dostupnosti nie je zapnutá"
        val busy = service.isBusy()
        if (!service.submit(command)) return "služba neprijala príkaz"
        return if (busy) "zaradené, spustí sa po práve bežiacom kroku" else "spustené, výsledok je v denníku"
    }
}
