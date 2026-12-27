package sk.brock.nahravac.hudba

import android.content.ComponentName
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import sk.brock.nahravac.hudba.logic.SoundLabels
import sk.brock.nahravac.hudba.logic.SoundOutcome
import sk.brock.nahravac.hudba.logic.Titles

/**
 * YouTube: kanál, „Add details“, „Upload“. Overená cesta (upload intent) nemá tlačidlo zvuku. So zvukom sa skúsi
 * zdieľanie do editora Shorts; ak tam tlačidlo zvuku nie je, ide sa videom „full“. Táto časť je neoverená.
 */
class YouTubeFlow(private val d: Driver, private val step: SoundStep, private val labels: SoundLabels) {
    private val app = "com.google.android.youtube"

    fun run(u: Upload): FlowResult {
        val channel = u.job.account.removePrefix("@")
        d.status("YouTube: kontrolujem kanál $channel")
        switchChannel(channel)
        var sound: SoundResult? = null
        if (u.wantSound) {
            sound = soundViaEditor(u)
            if (sound.outcome != SoundOutcome.VERIFIED) {
                discard()
                return FlowResult(End.SOUND, sound)
            }
        } else {
            d.status("YouTube: otváram nahrávanie")
            val upload = sendIntent(app, u.uri)
            upload.action = "com.google.android.youtube.intent.action.UPLOAD"
            upload.setDataAndType(u.uri, "video/mp4")
            upload.component = ComponentName(app, "com.google.android.apps.youtube.app.application.Shell_UploadActivity")
            d.start(upload)
        }

        d.poll(30_000) { d.contains("Add details") } ?: throw FlowFail("obrazovka Add details sa neotvorila")
        if (d.poll(8_000) { d.contains(channel) } == null) throw FlowFail("na obrazovke Add details nevidno kanál $channel")
        writeTitle(u.title)
        audience()
        description(u.caption, u.title)
        visibility()
        if (uploadButton() == null) d.scrollUp()

        val tap = d.finalTap("Upload", false, u.isDry, { uploadButton() }, { problem(u.title) }, u.markSent)
        return when (tap) {
            Tap.DRY -> {
                discard()
                FlowResult(End.DRY_OK, sound)
            }
            Tap.BLOCKED -> {
                discard()
                throw FlowFail("odoslanie zastavené pred ťuknutím")
            }
            Tap.TAPPED -> {
                val gone = d.poll(90_000) {
                    if (d.front() == app && d.nodes().isNotEmpty() && d.contains("Add details") == null) true else null
                }
                d.sleep(20_000)
                FlowResult(if (gone == true) End.SENT else End.SENT_UNVERIFIED, sound)
            }
        }
    }

    private fun soundViaEditor(u: Upload): SoundResult {
        val none = SoundResult(SoundOutcome.MISSING, null, "")
        val send: Intent = sendIntent(app, u.uri)
        if (send.resolveActivity(d.service.packageManager) == null) {
            d.log("YouTube neprijíma zdieľané video, zvuk sa pridať nedá")
            return none
        }
        d.status("YouTube: skúšam editor Shorts")
        d.start(send)
        d.poll(20_000) { d.find(labels.open) ?: d.contains("Add details") }
        if (d.find(labels.open) == null) {
            d.log("YouTube: editor s tlačidlom zvuku sa neotvoril")
            RunLog.screenshot(d.service, "youtube")
            RunLog.tree(d.service, "youtube", d.nodes())
            return none
        }
        val result = step.run(u.specs)
        if (result.outcome != SoundOutcome.VERIFIED) return result
        var taps = 0
        while (d.contains("Add details") == null && taps < 3) {
            d.find(listOf("Next", "Done"))?.let { d.tap(it) }
            taps++
            d.sleep(3000)
        }
        return result
    }

    private fun switchChannel(name: String) {
        d.launch(app)
        openYou()
        for (attempt in 0 until 3) {
            if (channelShown(name)) return
            val button = d.contains("Switch account") ?: d.contains("Accounts")
                ?: throw FlowFail("YouTube: prepínač kanálov nevidno")
            d.click(button)
            d.sleep(2500)
            // Podľa mena, ak ho vidno; inak podľa poradia, ale len prvé dva riadky (ostatné účty sa nikdy neťukajú).
            val rows = d.poll(10_000) { accountRows().takeIf { it.isNotEmpty() } } ?: break
            val pick = rows.firstOrNull { row -> Nodes.subtree(row).any { isRowOf(Nodes.label(it), name) } }
                ?: (if (attempt < 2) rows.getOrNull(attempt) else null) ?: break
            d.click(pick)
            d.sleep(4000)
            openYou()
        }
        if (!channelShown(name)) throw FlowFail("YouTube: kanál $name sa nepodarilo prepnúť")
    }

    private fun openYou() {
        val bottom = d.screen.y * 80 / 100
        val you = d.poll(30_000) {
            d.nodes().firstOrNull {
                d.onScreen(it) && Nodes.bounds(it).top > bottom &&
                    (Nodes.label(it).equals("You", ignoreCase = true) || Nodes.label(it).equals("Ty", ignoreCase = true))
            }
        } ?: throw FlowFail("YouTube: karta You nevidno")
        d.click(you)
        d.sleep(3000)
    }

    private fun channelShown(name: String): Boolean {
        val limit = d.screen.y * 30 / 100
        return d.poll(6_000) {
            d.nodes().firstOrNull {
                d.onScreen(it) && Nodes.bounds(it).top < limit && Nodes.label(it).equals(name, ignoreCase = true)
            }
        } != null
    }

    private fun isRowOf(label: String, name: String): Boolean =
        label.equals(name, ignoreCase = true) || label.startsWith("$name,", ignoreCase = true) ||
            label.startsWith("Selected account: $name,", ignoreCase = true)

    /** Riadky účtov zhora nadol bez posledného („Manage accounts“); riadky nemajú čitateľný text, rozhoduje poradie. */
    private fun accountRows(): List<AccessibilityNodeInfo> {
        val list = d.byId("contextual_sheet_elements_recycler_view") ?: return emptyList()
        return Nodes.subtree(list).filter { n ->
            val r = Nodes.bounds(n)
            n.isClickable && d.onScreen(n) && r.height() in 90..260 && r.width() > d.screen.x / 2
        }.distinctBy { Nodes.bounds(it).top }.sortedBy { Nodes.bounds(it).top }.dropLast(1)
    }

    private fun writeTitle(title: String) {
        val field = d.poll(10_000) {
            d.nodes().firstOrNull {
                d.onScreen(it) && it.isEditable &&
                    (it.hintText?.toString()?.contains("Create a title", ignoreCase = true) == true ||
                        it.className?.toString()?.endsWith("EditText") == true)
            }
        } ?: throw FlowFail("pole názvu sa nenašlo")
        d.setText(field, title)
        d.sleep(1000)
        if (d.keyboardShown()) d.back()
        if (!titleShown(title)) throw FlowFail("názov sa nevpísal")
    }

    private fun titleShown(title: String): Boolean =
        d.nodes().any { it.isEditable && isTitle(it, title) }

    private fun isTitle(n: AccessibilityNodeInfo, title: String): Boolean = Titles.captionShown(n.text?.toString(), title, 30)

    private fun audience() {
        if (d.contains("not Made for Kids") != null) return
        var row = d.contains("Select audience")
        var scrolls = 0
        while (row == null && scrolls < 3) {
            d.scrollUp()
            scrolls++
            row = d.contains("Select audience")
        }
        d.click(row ?: throw FlowFail("voľba publika sa nenašla"))
        d.sleep(2000)
        val option = d.poll(25_000) { d.contains("not Made for Kids") } ?: throw FlowFail("možnosť not Made for Kids sa nenašla")
        d.click(option)
        d.sleep(1500)
        backToDetails("výbere publika")
    }

    /** Z podstránky späť na „Add details“; keď sa nevráti, nič sa neposiela. */
    private fun backToDetails(after: String) {
        for (i in 0 until 3) {
            if (d.poll(2_500) { d.contains("Add details") } != null) return
            val up = d.find(listOf("Navigate up", "Back"))
            if (up != null) d.click(up) else d.back()
        }
        d.poll(8_000) { d.contains("Add details") } ?: throw FlowFail("po $after sa Add details nevrátilo")
    }

    private fun description(text: String, title: String) {
        var row = d.contains("Add description", editable = true)
        if (row == null) {
            d.find(listOf("Show more"))?.let {
                d.click(it)
                d.sleep(1500)
            }
            row = d.contains("Add description", editable = true)
        }
        if (row == null) throw FlowFail("pole popisu sa nenašlo")
        val inline = row.isEditable
        if (!inline) d.click(row)
        // Pole názvu ostáva v strome; popis sa doň nesmie vpísať.
        val field = if (inline) row else d.poll(8_000) {
            d.nodes().firstOrNull { d.onScreen(it) && it.isEditable && !isTitle(it, title) }
        }
        d.setText(field ?: throw FlowFail("pole popisu sa neotvorilo"), text)
        d.sleep(1000)
        if (d.keyboardShown()) d.back()
        if (!inline) backToDetails("popise")
    }

    private fun visibility() {
        // Presný text: slovo „private“ môže byť aj v názve alebo popise videa.
        val row = d.find(listOf("Private", "Unlisted"))
        if (row != null) {
            d.click(row)
            d.sleep(2000)
            val option = d.poll(10_000) { if (d.contains("Add details") == null) d.find(listOf("Public")) else null }
            d.tap(option ?: throw FlowFail("možnosť Public sa nenašla"))
            d.sleep(1500)
            d.find(listOf("Got it"))?.let {
                d.click(it)
                d.sleep(1000)
            }
            backToDetails("viditeľnosti")
        }
        if (notPublic()) throw FlowFail("viditeľnosť nie je Public")
        if (d.find(listOf("Public")) == null) d.log("YouTube: Public nevidno, viem len to, že nie je Private ani Unlisted")
    }

    private fun notPublic(): Boolean = d.nodes().any { n ->
        val l = Nodes.label(n).lowercase()
        d.onScreen(n) && !n.isEditable &&
            (l == "private" || l == "unlisted" || (l.startsWith("visibility") && (l.contains("private") || l.contains("unlisted"))))
    }

    private fun uploadButton(): AccessibilityNodeInfo? = d.nodes().firstOrNull { n ->
        d.onScreen(n) && n.isEnabled &&
            (n.viewIdResourceName?.endsWith("upload_bottom_button") == true ||
                (n.className?.toString() == "android.widget.Button" &&
                    listOf("Upload", "Upload Short").any { it.equals(Nodes.label(n), ignoreCase = true) }))
    }

    private fun problem(title: String): String? = when {
        !titleShown(title) -> "názov na obrazovke nesedí"
        d.contains("Select audience") != null -> "publikum nie je nastavené"
        notPublic() -> "viditeľnosť nie je Public"
        else -> null
    }

    private fun discard() {
        d.status("YouTube: zahadzujem koncept")
        for (i in 0 until 5) {
            val button = d.find(listOf("Discard"))
            if (button != null) {
                d.tap(button)
                d.sleep(1500)
                break
            }
            if (d.front() != app) break
            val up = d.find(listOf("Navigate up"))
            if (up != null) d.click(up) else d.back()
            d.sleep(1000)
        }
        d.home()
    }
}
