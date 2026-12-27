package sk.brock.nahravac.hudba

import android.content.ComponentName
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import sk.brock.nahravac.hudba.logic.Labels
import sk.brock.nahravac.hudba.logic.SoundOutcome
import sk.brock.nahravac.hudba.logic.Titles

/** Instagram: účet, Reels editor, zvuk, popis, „Share“. Zvuk v editore ešte nikdy nebol overený na mobile. */
class InstagramFlow(private val d: Driver, private val step: SoundStep) {
    private val app = "com.instagram.android"

    fun run(u: Upload): FlowResult {
        d.status("Instagram: kontrolujem účet ${u.job.account}")
        switchAccount(u.job.account.removePrefix("@"))
        d.status("Instagram: otváram video v editore")
        val send = sendIntent(app, u.uri)
        send.component = ComponentName(app, "com.instagram.share.handleractivity.ReelShareHandlerActivity")
        d.start(send)
        d.poll(30_000) { d.byId("clips_right_action_button") } ?: throw FlowFail("editor Reels sa neotvoril")
        d.sleep(2000)

        val sound = if (u.wantSound) step.run(u.specs) else null
        if (sound != null && sound.outcome != SoundOutcome.VERIFIED) {
            discard()
            return FlowResult(End.SOUND, sound)
        }

        var attempt = 0
        while (d.contains("New reel") == null && attempt < 3) {
            // Tlačidlo s konečným textom („Share“) tu nikdy neťukáme, na to je len finalTap.
            val next = d.byId("clips_right_action_button")
                ?.takeIf { n -> Nodes.label(n).let { it.isEmpty() || Labels.safe(it) } } ?: break
            if (attempt == 1) d.click(next) else d.tap(next)
            attempt++
            d.sleep(3000)
        }
        if (d.contains("New reel") == null) throw FlowFail("obrazovka New reel sa neotvorila")

        writeCaption(u.caption)
        if (d.contains("Others can now download") != null) {
            d.find(listOf("OK"))?.let {
                d.click(it)
                d.sleep(1500)
            }
        }
        var viaNext = false
        val first = d.byId("/share_button") ?: throw FlowFail("tlačidlo Share nevidno")
        if (Nodes.label(first).equals("Next", ignoreCase = true)) {
            d.click(first)
            viaNext = true
            d.poll(15_000) { shareButton() } ?: throw FlowFail("po Next sa neukázalo Share")
        }

        val tap = d.finalTap(
            "Share",
            false,
            u.isDry,
            { shareButton() },
            { if (viaNext || captionShown(u.caption)) null else "popis na obrazovke nesedí" },
            u.markSent,
        )
        return when (tap) {
            Tap.DRY -> {
                discard()
                FlowResult(End.DRY_OK, sound)
            }
            Tap.BLOCKED -> {
                discard()
                throw FlowFail("odoslanie zastavené pred ťuknutím")
            }
            Tap.TAPPED -> FlowResult(if (waitSent()) End.SENT else End.SENT_UNVERIFIED, sound)
        }
    }

    private fun shareButton(): AccessibilityNodeInfo? =
        d.byId("/share_button")?.takeIf { it.isEnabled && Nodes.label(it).equals("Share", ignoreCase = true) }

    private fun captionShown(caption: String): Boolean =
        d.nodes().any { d.onScreen(it) && Titles.captionShown(it.text?.toString(), caption) }

    private fun writeCaption(caption: String) {
        var field = d.editable()
        if (field == null) {
            d.contains("Write a caption", editable = true)?.let {
                d.click(it)
                d.sleep(1500)
            }
            field = d.editable()
        }
        d.setText(field ?: throw FlowFail("pole popisu sa nenašlo"), caption)
        d.sleep(1000)
        if (d.keyboardShown()) d.back()
        if (!captionShown(caption)) throw FlowFail("popis sa nevpísal")
    }

    /** Odoslané = tlačidlo Share je aspoň 8 s preč (do 120 s), potom ešte 20 s na nahratie. */
    private fun waitSent(): Boolean {
        val end = SystemClock.elapsedRealtime() + 120_000
        var goneSince = 0L
        var sent = false
        while (SystemClock.elapsedRealtime() < end) {
            val now = SystemClock.elapsedRealtime()
            if (d.front() == app && d.nodes().isNotEmpty() && d.byId("/share_button") == null) {
                if (goneSince == 0L) goneSince = now
                if (now - goneSince >= 8_000) {
                    sent = true
                    break
                }
            } else {
                goneSince = 0L
            }
            d.sleep(1000)
        }
        d.sleep(20_000)
        return sent
    }

    private fun discard() {
        d.status("Instagram: zahadzujem koncept")
        for (i in 0 until 7) {
            val again = d.find(listOf("Start Again", "Start over", "Discard"))
            if (again != null) {
                d.tap(again)
                d.sleep(1500)
                break
            }
            val cancel = d.byId("gallery_cancel_button")
            if (cancel != null) {
                d.click(cancel)
                d.sleep(1500)
                break
            }
            if (d.byId("profile_tab") != null || d.front() != app) break
            d.back()
        }
        d.home()
    }

    private fun isUser(n: AccessibilityNodeInfo, user: String): Boolean =
        Nodes.label(n).removePrefix("@").equals(user, ignoreCase = true)

    private fun switchAccount(user: String) {
        d.launch(app)
        d.byId("appirater_cancel_button")?.let {
            d.click(it)
            d.sleep(1000)
        }
        val tab = d.poll(30_000) { d.byId("profile_tab") } ?: throw FlowFail("Instagram: karta profilu nevidno")
        d.longPress(tab)
        d.sleep(2000)
        for (i in 0 until 3) {
            val row = d.poll(8_000) { d.nodes().firstOrNull { d.onScreen(it) && isUser(it, user) } } ?: break
            // Instagram prijme ACTION_CLICK aj bez účinku (poznatok pôvodného nahrávača), preto najprv dotyk.
            if (i == 1) d.click(row) else d.tap(row)
            d.sleep(3500)
            if (d.contains("Add Instagram") == null) break
        }
        if (d.contains("Add Instagram") != null) d.back()
        val profile = d.poll(15_000) { d.byId("profile_tab") } ?: throw FlowFail("Instagram: karta profilu nevidno")
        d.tap(profile)
        d.sleep(2500)
        val limit = d.screen.y / 5
        val shown = d.poll(10_000) {
            d.nodes().firstOrNull { d.onScreen(it) && Nodes.bounds(it).top < limit && isUser(it, user) }
        }
        if (shown == null) throw FlowFail("Instagram: účet $user sa nepodarilo overiť")
    }
}
