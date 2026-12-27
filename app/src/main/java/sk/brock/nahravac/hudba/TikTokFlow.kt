package sk.brock.nahravac.hudba

import android.view.accessibility.AccessibilityNodeInfo
import sk.brock.nahravac.hudba.logic.Accounts
import sk.brock.nahravac.hudba.logic.SoundOutcome
import sk.brock.nahravac.hudba.logic.Titles

/** TikTok: účet, zdieľanie do editora, zvuk, popis, „Post“. Kroky okrem zvuku sú z pôvodného nahrávača. */
class TikTokFlow(private val d: Driver, private val step: SoundStep) {
    private val packages = listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.zhiliaoapp.musically.go")
    private val postLabels = listOf("Uverejniť", "Zverejniť", "Publikovať", "Post", "Uverejnit")
    private val confirmLabels = listOf("Post Now", "Post anyway", "Uverejniť teraz", "Zverejniť teraz", "Publikovať teraz")

    fun run(u: Upload): FlowResult {
        val app = packages.firstOrNull { d.service.packageManager.getLaunchIntentForPackage(it) != null }
            ?: throw FlowFail("TikTok nie je nainštalovaný")
        d.status("TikTok: kontrolujem účet ${u.job.account}")
        ensureAccount(app, u.job.account)
        d.status("TikTok: otváram video v editore")
        d.pkg = app
        d.start(sendIntent(app, u.uri))
        d.poll(30_000) { nextButton() } ?: throw FlowFail("editor TikToku sa neotvoril")
        d.sleep(2500)

        val sound = if (u.wantSound) step.run(u.specs) else step.ensureNone()
        if (sound.outcome != SoundOutcome.VERIFIED && sound.outcome != SoundOutcome.NONE) {
            discard()
            return FlowResult(End.SOUND, sound)
        }

        var taps = 0
        while ((postButton() == null || d.editable() == null) && taps < 3) {
            nextButton()?.let { d.tap(it) }
            taps++
            d.sleep(3000)
        }
        writeCaption(u.caption)
        d.sleep(1000)

        val tap = d.finalTap(
            "Post",
            true,
            u.isDry,
            { postButton() },
            { if (captionShown(u.caption)) null else "popis na obrazovke nesedí" },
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
            Tap.TAPPED -> FlowResult(if (confirmPosted()) End.SENT else End.SENT_UNVERIFIED, sound)
        }
    }

    private fun nextButton(): AccessibilityNodeInfo? =
        if (d.editable() != null) null else d.find(listOf("Next", "Ďalej"))

    private fun postButton(): AccessibilityNodeInfo? = d.nodes()
        .filter { n -> d.onScreen(n) && postLabels.any { it.equals(Nodes.label(n), ignoreCase = true) } }
        .maxByOrNull { Nodes.bounds(it).top }

    private fun captionShown(caption: String): Boolean =
        d.nodes().any { it.isEditable && d.onScreen(it) && Titles.captionShown(it.text?.toString(), caption) }

    private fun writeCaption(caption: String) {
        for (attempt in 1..2) {
            val field = d.editable() ?: break
            d.tap(field)
            d.sleep(1000)
            d.setText(d.editable() ?: field, caption)
            d.sleep(800)
            if (d.keyboardShown() || postButton() == null) d.back(1500)
            if (captionShown(caption) && postButton() != null) return
        }
        throw FlowFail("popis sa nedá vpísať alebo nevidno tlačidlo Post")
    }

    /** Po ťuknutí: potvrdzovacie okno a zmiznutie tlačidla Post do 15 s. */
    private fun confirmPosted(): Boolean {
        var confirms = 0
        val gone = d.poll(15_000) {
            // Prázdny strom nie je dôkaz, že tlačidlo zmizlo.
            if (d.nodes().isEmpty()) return@poll null
            val confirm = d.find(confirmLabels)
            if (confirm != null && confirms < 2) {
                confirms++
                d.tap(confirm)
                null
            } else if (confirm == null && postButton() == null) {
                true
            } else {
                null
            }
        }
        d.sleep(20_000)
        return gone == true
    }

    private fun discard() {
        d.status("TikTok: zahadzujem koncept")
        for (i in 0 until 5) {
            val button = d.find(listOf("Discard", "Zahodiť"))
            if (button != null) {
                d.tap(button)
                d.sleep(1500)
                break
            }
            if (d.front() != d.pkg) break
            d.back(1200)
        }
        d.home()
    }

    private fun ensureAccount(app: String, account: String) {
        val keys = Accounts.keys(account)
        if (keys.isEmpty()) throw FlowFail("účet $account je prikrátky na spoľahlivé rozpoznanie")
        for (attempt in 1..2) {
            if (switchOnce(app, keys)) return
        }
        throw FlowFail("nepodarilo sa prepnúť na účet $account")
    }

    private fun switchOnce(app: String, keys: List<String>): Boolean {
        openProfile(app)
        if (onProfile(keys)) return true
        val top = d.screen.y * 15 / 100
        val switcher = d.nodes().firstOrNull { n ->
            val label = Nodes.label(n).lowercase()
            d.onScreen(n) && Nodes.bounds(n).top < top && (label.contains("switch account") || label.contains("prepnúť účet"))
        }
        val title = switcher ?: d.nodes().firstOrNull { n ->
            val r = Nodes.bounds(n)
            d.onScreen(n) && !n.text.isNullOrBlank() && r.top < top &&
                r.centerX() > d.screen.x / 4 && r.centerX() < d.screen.x * 3 / 4 && Nodes.clickableAncestor(n) != null
        }
        if (title != null) d.tap(title) else d.tapRel(0.5, 0.064)
        d.sleep(1500)
        val row = d.poll(5_000) {
            val shown = d.nodes().filter { d.onScreen(it) && !it.isEditable }
            shown.firstOrNull { Accounts.row(Nodes.label(it), keys) }
                ?: shown.firstOrNull { Accounts.cutRow(Nodes.label(it), keys) }
        }
        if (row == null) {
            d.back()
            return false
        }
        d.tap(row)
        d.sleep(3000)
        openProfile(app)
        return onProfile(keys)
    }

    private fun openProfile(app: String) {
        d.launch(app)
        val bottom = d.screen.y * 80 / 100
        val tab = d.poll(8_000) {
            d.nodes().firstOrNull { n ->
                d.onScreen(n) && Nodes.bounds(n).top > bottom &&
                    listOf("Profile", "Profil", "Me").any { it.equals(Nodes.label(n), ignoreCase = true) }
            }
        }
        if (tab != null) d.tap(tab) else d.tapRel(0.9, 0.96)
        d.sleep(2000)
    }

    private fun onProfile(keys: List<String>): Boolean {
        val limit = d.screen.y * 40 / 100
        return d.poll(8_000) {
            d.nodes().firstOrNull {
                d.onScreen(it) && Nodes.bounds(it).top < limit &&
                    (Accounts.exact(it.text?.toString(), keys) || Accounts.exact(it.contentDescription?.toString(), keys))
            }
        } != null
    }
}
