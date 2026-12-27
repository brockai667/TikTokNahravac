package sk.brock.nahravac.hudba

import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import sk.brock.nahravac.hudba.logic.Chip
import sk.brock.nahravac.hudba.logic.RowParser
import sk.brock.nahravac.hudba.logic.Slider
import sk.brock.nahravac.hudba.logic.SoundLabels
import sk.brock.nahravac.hudba.logic.SoundMatch
import sk.brock.nahravac.hudba.logic.SoundOutcome
import sk.brock.nahravac.hudba.logic.SoundSpec
import sk.brock.nahravac.hudba.logic.SoundState
import sk.brock.nahravac.hudba.logic.Volume

class SoundResult(val outcome: SoundOutcome, val used: SoundSpec?, val seen: String)

/**
 * Pripojenie zvuku v editore. Overený je len štítok TikToku; panel hľadania, riadky, „Use“ a hlasitosť sa na
 * mobile ešte nikdy nečítali, takže pri neznámej obrazovke krok skončí chybou a nič sa nepošle.
 * [chipId] je len pre TikTok: tam sa stav číta zo štítku; inde sa hľadá názov zvuku kdekoľvek na obrazovke.
 */
class SoundStep(
    private val d: Driver,
    private val labels: SoundLabels,
    private val chipId: String?,
    private val onMiss: (String) -> Unit,
    private val onFound: (String) -> Unit,
    private val inEditor: () -> Boolean,
) {
    private fun chip(): Pair<String?, AccessibilityNodeInfo?> {
        val all = d.texts()
        val found = Chip.find(all.map { it.first }, d.screen.y, chipId, labels.none) ?: return null to null
        return found.label to all.first { it.first === found }.second
    }

    private fun panelOpen(): Boolean = d.editable() != null

    /** Je ešte otvorený zoznam výsledkov? Riadok zoznamu má názov aj interpreta, tlačidlá editora len jeden text. */
    private fun listOpen(): Boolean = rows().count { it.artist.isNotEmpty() } >= 2

    private fun verified(specs: List<SoundSpec>): Pair<SoundSpec, String>? {
        if (panelOpen()) return null
        // Bez štítku (Instagram, YouTube) by názov v otvorenom zozname vyzeral ako pripojený zvuk.
        if (chipId == null && (!inEditor() || listOpen())) return null
        val seen = if (chipId != null) listOfNotNull(chip().first) else d.texts().mapNotNull { it.first.label }
        for (spec in specs) {
            val hit = seen.firstOrNull { Chip.classify(it, spec, labels.none) == SoundState.VERIFIED }
            if (hit != null) return spec to hit
        }
        return null
    }

    /** Len TikTok: bez hudby z knižnice musí štítok ukazovať „Add sound“. Cudzí zvuk sa skúsi odstrániť raz. */
    fun ensureNone(): SoundResult {
        d.poll(10_000) { chip().first }
        var seen = chip().first
        var state = Chip.classify(seen, null, labels.none)
        if (state == SoundState.OTHER) {
            remove()
            seen = chip().first
            state = Chip.classify(seen, null, labels.none)
        }
        val outcome = when (state) {
            SoundState.NONE -> SoundOutcome.NONE
            SoundState.UNREADABLE -> SoundOutcome.UNREADABLE
            else -> SoundOutcome.OTHER_STUCK
        }
        return SoundResult(outcome, null, seen.orEmpty())
    }

    private fun remove() {
        val direct = d.find(labels.remove)
        if (direct != null) {
            d.tap(direct)
            d.sleep(1500)
            return
        }
        val node = chip().second ?: return
        d.tap(node)
        d.sleep(2000)
        d.find(labels.remove)?.let {
            d.tap(it)
            d.sleep(1500)
        }
        if (panelOpen()) d.back()
    }

    /** Pripojí zvuk, nastaví hlasitosti a ešte raz overí, že tam ostal. */
    fun run(specs: List<SoundSpec>): SoundResult {
        val result = add(specs)
        val used = result.used ?: return result
        if (!volumes(used) || verified(listOf(used)) == null) {
            return SoundResult(SoundOutcome.UI_ERROR, null, result.seen)
        }
        if (used.startS != null) d.log("začiatok pesničky (start_s) táto verzia nenastavuje")
        return result
    }

    private fun add(specs: List<SoundSpec>): SoundResult {
        if (specs.isEmpty()) return SoundResult(SoundOutcome.MISSING, null, "")
        if (chipId != null) d.poll(10_000) { chip().first }
        verified(specs)?.let { return SoundResult(SoundOutcome.VERIFIED, it.first, it.second) }
        if (chipId != null) {
            val state = Chip.classify(chip().first, null, labels.none)
            if (state == SoundState.OTHER) {
                remove()
                val after = chip().first
                if (Chip.classify(after, null, labels.none) != SoundState.NONE) {
                    return SoundResult(SoundOutcome.OTHER_STUCK, null, after.orEmpty())
                }
            }
        }
        val opener = d.poll(10_000) { chip().second ?: d.find(labels.open) }
            ?: return fail("tlačidlo zvuku nevidno")
        d.tap(opener)
        d.sleep(2500)

        var sawRows = false
        for (spec in specs) {
            val field = searchField() ?: return fail("hľadanie zvuku sa neotvorilo")
            d.setText(field, spec.query)
            d.sleep(500)
            d.enter(field)
            d.sleep(3000)
            var match = SoundMatch.match(rows(), spec)
            var scrolls = 0
            while (match == null && scrolls < 2 && rows().isNotEmpty()) {
                d.scrollUp()
                scrolls++
                match = SoundMatch.match(rows(), spec)
            }
            if (match == null) {
                if (rows().isNotEmpty()) {
                    sawRows = true
                    onMiss(spec.bookKey)
                    d.log("zvuk „${spec.title}“ sa medzi výsledkami nenašiel")
                }
                continue
            }
            d.status("Zvuk: ${match.title} - ${match.artist}")
            d.tapAt(match.box.centerX, match.box.centerY)
            d.sleep(2500)
            useButton(match.box.top, match.box.bottom)?.let {
                d.tap(it)
                d.sleep(2500)
            }
            val stillOpen = if (chipId == null) !inEditor() || listOpen() else rows().any { SoundMatch.fits(it, spec) }
            if (panelOpen() || stillOpen) d.back()
            d.sleep(1500)
            val ok = verified(listOf(spec))
            if (ok != null) {
                onFound(spec.bookKey)
                return SoundResult(SoundOutcome.VERIFIED, spec, ok.second)
            }
            return afterWrongPick()
        }
        if (panelOpen()) d.back()
        if (panelOpen()) d.back()
        return if (sawRows) SoundResult(SoundOutcome.MISSING, null, "") else fail("výsledky hľadania sa nedajú prečítať")
    }

    private fun afterWrongPick(): SoundResult {
        if (chipId == null) return fail("po výbere nevidno názov zvuku")
        val seen = chip().first
        return when (Chip.classify(seen, null, labels.none)) {
            SoundState.NONE -> fail("zvuk sa nepripojil")
            SoundState.UNREADABLE -> SoundResult(SoundOutcome.UNREADABLE, null, "")
            else -> {
                remove()
                val after = chip().first
                if (Chip.classify(after, null, labels.none) == SoundState.NONE) {
                    fail("pripojil sa iný zvuk: $seen")
                } else {
                    SoundResult(SoundOutcome.OTHER_STUCK, null, after.orEmpty())
                }
            }
        }
    }

    private fun fail(reason: String): SoundResult {
        d.log("zvuk: $reason")
        RunLog.screenshot(d.service, "zvuk")
        RunLog.tree(d.service, "zvuk", d.nodes())
        return SoundResult(SoundOutcome.UI_ERROR, null, "")
    }

    private fun rows() = RowParser.parse(d.texts().map { it.first }, d.screen.y)

    private fun searchField(): AccessibilityNodeInfo? {
        d.poll(3_000) { d.editable() }?.let { return it }
        d.find(labels.search)?.let {
            d.tap(it)
            d.sleep(1500)
        }
        return d.poll(5_000) { d.editable() }
    }

    /** Tlačidlo „Use“ v riadku [top]..[bottom], inak hocikde. */
    private fun useButton(top: Int, bottom: Int): AccessibilityNodeInfo? {
        val wanted = labels.use
        val inRow = d.nodes().firstOrNull { n ->
            val r = Nodes.bounds(n)
            d.onScreen(n) && r.centerY() in top..bottom && wanted.any { it.equals(Nodes.label(n), ignoreCase = true) }
        }
        return inRow ?: d.find(wanted)
    }

    /** Nastaví a spätne prečíta hlasitosti. false = požadovaná hlasitosť sa nedá overiť. */
    private fun volumes(spec: SoundSpec): Boolean {
        val wanted = listOf(spec.addedVolume to labels.addedSlider, spec.originalVolume to labels.originalSlider)
        if (wanted.all { it.first == null }) return true
        val open = d.find(labels.volume) ?: return false
        d.tap(open)
        d.sleep(1500)
        var ok = true
        for ((value, names) in wanted) {
            if (value == null) continue
            val before = sliders()
            val i = Volume.pick(before.map { it.first }, d.texts().map { it.first }, names, labels.addedSlider + labels.originalSlider)
            if (i == null) {
                d.log("posuvník hlasitosti „${names.first()}“ nevidno")
                ok = false
                continue
            }
            val (slider, node) = before[i]
            val args = Bundle().apply {
                putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, Volume.progressFor(value, slider.min, slider.max))
            }
            node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, args)
            d.sleep(800)
            val read = sliders().getOrNull(i)?.let { Volume.read(it.first) }
            d.log("hlasitosť ${names.first()}: chcem $value, čítam $read")
            if (!Volume.close(read, value)) ok = false
        }
        if (!ok) {
            RunLog.screenshot(d.service, "hlasitost")
            RunLog.tree(d.service, "hlasitost", d.nodes())
        }
        val done = d.find(labels.use)
        if (done != null) d.tap(done) else d.back()
        d.sleep(1500)
        return ok
    }

    private fun sliders(): List<Pair<Slider, AccessibilityNodeInfo>> = d.nodes()
        .filter { it.rangeInfo != null && d.onScreen(it) }
        .mapNotNull { n ->
            val range = n.rangeInfo ?: return@mapNotNull null
            Slider(Nodes.box(Nodes.bounds(n)), n.contentDescription?.toString(), range.min, range.max, range.current) to n
        }
}
