package sk.brock.nahravac

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatické nahrávanie aj učenie. Beží na vlastnom vlákne (HandlerThread), hlavné vlákno nikdy neblokuje.
 * Pred každým kanálom appka sama prepne účet ([ensureAccount]), potom prehrá naučený postup: každý krok čaká,
 * kým obrazovka TikToku zodpovedá podpisu z učenia, a prvok hľadá podľa textu (zahmlené ID TikToku sa nepoužívajú),
 * inak ťukne na zaznamenané miesto. Karta ([Overlay]) ukazuje stav a vždy má tlačidlo Stop.
 */
class Replayer(
    private val service: AccessibilityService,
    private val overlay: Overlay,
) {
    /** Jedna položka fronty: epizóda a popis, ktorý sa vloží. */
    class Item(val episode: Episode, val caption: String, val phoneOnly: Boolean = false)

    private enum class Decision { RETRY, SKIP, STOP, CONFIRM }

    private enum class StepResult { OK, NOT_FOUND, FAILED }

    /** UNSURE = na Uverejniť sa ťuklo, ale potvrdenie neprišlo: kanál sa už neopakuje (inak hrozí dvojité video). */
    private enum class Outcome { DONE, SKIPPED, STOPPED, UNSURE }

    /** Výsledok čakania na obrazovku: OK, AHEAD = TikTok je už na obrazovke ďalšieho kroku, TIMEOUT. */
    private enum class Screen { OK, AHEAD, TIMEOUT }

    /** Stav profilu: je tam cieľový účet? [current] = kľúče účtu, ktorý je v hlavičke (ak je to náš kanál). */
    private class ProfileCheck(val isTarget: Boolean, val current: List<String>?)

    companion object {
        private const val START_WAIT_MS = 2_500L
        private const val MAX_GAP_MS = 1_500L
        private const val POLL_MS = 300L

        /** Po spustení appky: ako dlho čakať, kým ju služba uvidí, a ako dlho po novom načítaní okien ([ensureSeen]). */
        private const val SEEN_WAIT_MS = 10_000L
        private const val SEEN_RETRY_MS = 5_000L

        /** Čakanie na obrazovku kroku (podpis); po výbere videa dlhšie (video sa spracúva). */
        private const val SCREEN_TIMEOUT_MS = 15_000L
        private const val AFTER_PICK_TIMEOUT_MS = 30_000L

        /** Vyskakovacie okno z učenia (Not now…): keď sa do 5 s neukáže, krok sa ticho preskočí. */
        private const val OPTIONAL_TIMEOUT_MS = 5_000L

        /** Krok sa preskočí ako už hotový, ak je TikTok aspoň takto dlho na obrazovke ďalšieho kroku. */
        private const val AHEAD_AFTER_MS = 3_000L

        /** Po tomto čase stačí na zhodu obrazovky, že predošlá obrazovka zmizla (nové texty kroku nemusia byť). */
        private const val RELAX_MS = 8_000L

        /** Po zhode obrazovky: ako dlho hľadať prvok podľa textu, kým sa ťukne na zaznamenané miesto. */
        private const val LABEL_WAIT_MS = 2_000L

        /** Hľadanie Uverejniť, účtu a poľa popisu (bez zálohy podľa polohy). */
        private const val TARGET_WAIT_MS = 5_000L

        // Nech sa nahrávanie v TikToku rozbehne, kým ďalší kanál TikTok znova spustí.
        private const val AFTER_POST_WAIT_MS = 20_000L

        /** Po ťuku na Uverejniť: ako dlho čakať, kým obrazovka s Uverejniť zmizne, ako často pozerať, koľkokrát potvrdiť. */
        private const val POSTED_WAIT_MS = 15_000L
        private const val POSTED_POLL_MS = 500L
        private const val MAX_CONFIRMS = 2

        /** Potvrdenie po Uverejniť („Post video publicly?“) - na toto appka ťukne sama. */
        private val POST_CONFIRM = listOf("Post Now", "Post anyway", "Uverejniť teraz", "Zverejniť teraz", "Publikovať teraz")

        /** Po koľkých ms bez zhody sa začnú zatvárať vyskakovacie okná a ako často. */
        private const val DISMISS_AFTER_MS = 4_000L
        private const val DISMISS_EVERY_MS = 3_000L

        /** Prepínanie účtu: profil, zoznam účtov, prepnutie, pauza po ťuku na účet. */
        private const val PROFILE_WAIT_MS = 8_000L
        private const val LIST_WAIT_MS = 5_000L
        private const val SWITCH_WAIT_MS = 10_000L
        private const val AFTER_ACCOUNT_TAP_MS = 3_000L

        /** Hlavička profilu = horných 40 % obrazovky, horná lišta = horných 15 %. */
        private const val TOP_HEADER = 0.40f
        private const val TOP_BAR = 0.15f

        /** Pauza po vypnutí dotykov našich okien pred gestom (kým sa zmena okien prejaví). */
        private const val GESTURE_SETTLE_MS = 50L

        /** Tlačidlá, ktoré sa smú samé stlačiť pri zatváraní okna (nikdy OK, Zrušiť, Povoliť, Zahodiť a pod.). */
        private val SAFE_DISMISS = listOf(
            "Not now", "Nie teraz", "Teraz nie", "Later", "Neskôr", "Skip", "Preskočiť",
            "Got it", "Rozumiem", "Close", "Zavrieť", "Dismiss",
        )

        /** Na toto appka nikdy neťukne (okamžite uverejní príbeh). */
        private val FORBIDDEN = listOf("Your Story", "Tvoj príbeh", "Váš príbeh")

        private val PROFILE_LABELS = listOf("Profile", "Profil", "Me")
        private val SWITCH_WORDS = listOf("switch account", "prepnúť účet")

        /** Texty výberu videa v galérii: krok po ňom čaká dlhšie. */
        private val PICKER_WORDS = listOf("Recents", "All", "Videos")

        /** Bez obsluhy: pokusy na kanál (vždy od spustenia TikToku), na stiahnutie a na prepnutie účtu. */
        private const val EPISODE_ATTEMPTS = 3
        private const val DOWNLOAD_ATTEMPTS = 3
        private const val SWITCH_ATTEMPTS = 2

        /** Ťuk sa stratil: predošlá obrazovka svieti takto dlho bez zmeny -> ťuk sa zopakuje (najviac 2×). */
        private const val LOST_TAP_MS = 8_000L
        private const val MAX_REPEATS = 2

        /** Galéria videí: najviac takto dlho čakať na náhľady (trvanie „0:42“), kým sa ťukne na video. */
        private const val GRID_WAIT_MS = 6_000L
        private val DURATION = Regex("^\\d{1,2}:\\d{2}$")

        /** Nahratie cez zdieľanie ([playShare]): otvorenie editora s videom, jeho ustálenie, stránka s popisom, ťuky na Next. */
        private const val SHARE_STEPS = 4
        private const val EDITOR_WAIT_MS = 30_000L
        private const val EDITOR_SETTLE_MS = 2_500L
        private const val POST_PAGE_WAIT_MS = 12_000L
        private const val NEXT_TAPS = 3
        private const val CAPTION_ATTEMPTS = 2
/** Označenie účtu v popise („@boxabl“); bodka na konci k nemu nepatrí, e-mail to nie je. */
private val MENTION = Regex("(?<![A-Za-z0-9._@/])@[A-Za-z0-9._]*[A-Za-z0-9_]")

        /** Tlačidlo editora, ktoré vedie na stránku s popisom (nikdy „Your Story“ vedľa neho). */
        private val EDITOR_NEXT = listOf("Next", "Ďalej")

        /** Text priebehu („45 %“): TikTok niečo spracúva, ťuk sa neopakuje. */
        private val PERCENT = Regex("\\d{1,3}\\s?%")
        /** Texty (malými písmenami), pri ktorých TikTok ešte niečo načítava - ťuk sa vtedy neopakuje. */
        private val BUSY_WORDS = listOf("loading", "processing", "načítava", "spracúva", "uploading")

        /** Meno účtu v hlavičke vlastného profilu (stred hornej lišty), ak sa nenájde ako text. */
        private const val HEADER_Y = 0.064f

        /** Odoslanie príspevku do kampane Content Rewards (Chrome). */
        private const val CHROME = "com.android.chrome"
        private const val CAMPAIGN_PREFIX = "https://contentrewards.com/c/campaigns/"
        private const val CAMPAIGN_FIRST_WAIT_MS = 60_000L
        private const val CAMPAIGN_RETRY_WAIT_MS = 60_000L
        private const val CAMPAIGN_ATTEMPTS = 6
        private const val SUBMIT_BUTTON_WAIT_MS = 25_000L
        private const val CHOOSE_WAIT_MS = 15_000L
        private const val RESULT_WAIT_MS = 20_000L
        /** „Hold to confirm“ chce podržať 1 s. */
        private const val HOLD_MS = 1_800L
        private const val MENTION_TRIES = 6
        private const val CLS_BUTTON = "android.widget.Button"
        private const val CLS_TOGGLE = "android.widget.ToggleButton"
        private const val CLS_CHECKBOX = "android.widget.CheckBox"
        private const val CLS_TEXTVIEW = "android.widget.TextView"
        private val SUBMIT_N_CLIPS = Regex("Submit \\d+ clips")
        private val WHITESPACE = Regex("[\\s\\u00A0]+")
    }

    @Volatile
    var running = false
        private set

    @Volatile
    private var stopped = false

    private val decisions = LinkedBlockingQueue<Decision>()
    private val main = Handler(Looper.getMainLooper())
    private var note = ""

    /** Priebeh prehrávania epizódy (krok: výsledok) - ide do diagnostiky. Len na pracovnom vlákne. */
    private val runLog = ArrayList<String>()

    /** Klávesnicu v tomto behu skryl [writeDescription]; obnoví ju [afterRun]. Len na pracovnom vlákne. */
    private var keyboardHidden = false

    /** Beh je skúška so starým zoznamom okien ([Nodes.fakeBlind]); jeho poznámky sa tak označia. */
    private var simulated = false

    /** Bežiace učenie (len na hlavnom vlákne). */
    private var recorder: Recorder? = null

    private val channels: List<Channel> by lazy {
        try {
            Repo.loadChannels(service)
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Kľúče účtov všetkých kanálov. */
    private val allKeys: List<String> by lazy { channels.flatMap { Accounts.keys(it) }.distinct() }

    /** Spustí frontu na pozadí. False, ak už niečo beží alebo je fronta prázdna. */
    fun runAll(items: List<Item>): Boolean {
        if (items.isEmpty()) return false
        return startThread { runQueue(items) }
    }

    /** Učenie na epizóde [ep]: prepne účet, otvorí TikTok a nahráva dotyky. False, ak už niečo beží. */
    fun learn(ep: Episode, caption: String): Boolean = startThread { learnUpload(ep, caption) }

    private fun startThread(block: () -> Unit): Boolean {
        if (running) return false
        running = true
        stopped = false
        decisions.clear()
        val thread = HandlerThread("nahravac-replay")
        thread.start()
        Handler(thread.looper).post {
            try {
                block()
            } catch (e: Exception) {
                overlay.setReplayPassThrough(false)
                overlay.show(
                    "Chyba: ${e.javaClass.simpleName}: ${e.message ?: ""}",
                    OverlayButton("Zavrieť") { overlay.hide() },
                )
            } finally {
                afterRun()
                running = false
                thread.quitSafely()
            }
        }
        return true
    }

    /** Vráti, čo beh dočasne zmenil: skúšku slepoty, sledovanie okien ([ensureSeen]) a klávesnicu ([writeDescription]). */
    private fun afterRun() {
        Nodes.fakeBlind = 0
        simulated = false
        if (!Nodes.isTracking(service)) Nodes.trackWindows(service, true)
        if (keyboardHidden) {
            setKeyboard(AccessibilityService.SHOW_MODE_AUTO)
            keyboardHidden = false
        }
    }

    private fun setKeyboard(mode: Int): Boolean = try {
        service.softKeyboardController.setShowMode(mode)
    } catch (e: Exception) {
        false
    }

    /** Okamžite zastaví celú frontu aj učenie. */
    fun stop() {
        stopped = true
        decisions.offer(Decision.STOP)
        main.post {
            recorder?.abort()
            recorder = null
        }
        if (running) overlay.show("Zastavujem…")
    }

    // ------------------------------------------------------------------
    // Fronta
    // ------------------------------------------------------------------

    /**
     * Bez obsluhy: appka sa nikdy nepýta. Každý kanál má [EPISODE_ATTEMPTS] pokusov; kanál, ktorý nevyšiel, sa preskočí
     * (diagnostika sa uloží) a na konci ide ešte raz (2. kolo). Zastaví ju len Stop alebo nenaučený postup.
     */
    private fun runQueue(items: List<Item>) {
        var okCount = 0
        var queue = items
        val failed = ArrayList<Item>()
        val unsure = ArrayList<Item>()
        val forCampaign = ArrayList<Item>()
        val phone = try {
            Repo.fetchPhonePosts(service)
        } catch (e: Exception) {
            emptySet()
        }
        round@ for (round in 1..2) {
            failed.clear()
            for (item in queue) {
                if (stopped) break@round
                Diag.lastReason = ""
                val outcome = if (item.phoneOnly) Outcome.DONE else try {
                    runItem(item)
                } catch (e: Exception) {
                    // Chyba jedného kanála nezastaví celú frontu.
                    Diag.save(service, "Chyba: ${e.javaClass.simpleName}: ${e.message ?: ""}", item.episode.channel.name, null, 0)
                    when {
                        stopped -> Outcome.STOPPED
                        Store.isDone(service, item.episode.key) -> Outcome.UNSURE // už sa ťuklo na Uverejniť
                        else -> Outcome.SKIPPED
                    }
                }
                when (outcome) {
                    Outcome.DONE -> {
                        okCount++
                        if (!item.phoneOnly) PhonePosts.countFree(service, item.episode, PhonePosts.TIKTOK)
                        if (!item.phoneOnly && !item.episode.campaignUrl.isNullOrBlank()) forCampaign.add(item)
                    }
                    Outcome.UNSURE -> {
                        unsure.add(item)
                        PhonePosts.countFree(service, item.episode, PhonePosts.TIKTOK)
                        tiktokFailed(item.episode, true)
                    }
                    Outcome.SKIPPED -> {
                        failed.add(item)
                        tiktokFailed(item.episode, false)
                    }
                    Outcome.STOPPED -> break@round
                }
                // Potom ten istý diel z mobilu na YouTube a Instagram (len v 1. kole; každá platforma si pamätá svoj stav).
                if (round == 1 && phone.isNotEmpty() && !stopped) runPhonePosts(item, phone)
            }
            if (failed.isEmpty()) break
            queue = ArrayList(failed)
            if (round == 1) {
                overlay.show("↻ Ešte raz: ${failed.joinToString { it.episode.channel.name }}", stopButton())
                sleepStoppable(2_000)
            }
        }
        val names = failed.map { it.episode.channel.name }.distinct()
        val unsureNames = unsure.map { it.episode.channel.name }.distinct()
        val head = if (stopped) "Zastavené" else "Hotovo"
        val tail = (if (names.isEmpty()) "" else "\nNepodarilo sa: ${names.joinToString()} (diagnostika uložená)") +
            (if (unsureNames.isEmpty()) "" else "\nNeoverené, pozri profil: ${unsureNames.joinToString()}")
        overlay.show("$head: $okCount z ${items.size} nahraných$tail")
        overlay.hideAfter(if (tail.isEmpty()) 6_000 else 30_000)
        if (!stopped) {
            // Koniec celého behu: po Post chvíľu počkať a domček, nech v TikToku nebeží video (upload ide na pozadí).
            sleepStoppable(4_000)
            if (forCampaign.isNotEmpty()) submitCampaigns(forCampaign)
            service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }
    }

    /** Diel, ktorý na TikToku nevyšiel, zapíše do posted.jsonl aj s dôvodom ([Diag.lastReason]); [sent] = na Uverejniť sa už ťuklo. */
    private fun tiktokFailed(ep: Episode, sent: Boolean) {
        val why = Diag.lastReason.ifEmpty { "TikTok sa nespustil" }
        Diag.appendPhonePost(service, ep, PhonePosts.TIKTOK, false, if (sent) "odoslané, neoverené ($why)" else why, false)
    }

    /** Pokyn kampane povolený len pre skúšku (extra `notice`), kým nie je vo feede. */
    @Volatile
    private var testNotice: String? = null

    /** Skúška odoslania do kampane (adb SUBMIT_TEST): 1 pokus, bez čakania 60 s; po skončení domček. */
    fun submitTest(url: String, caption: String, account: String, dry: Boolean, link: String? = null, notice: String? = null): Boolean = startThread {
        testNotice = notice
        val acct = account.trim().removePrefix("@")
        val r = if (link == "instagram") {
            submitInstagram(Submit("test", "instagram", acct, caption, null, null, url, null), dry)
        } else if (link != null) {
            submitLink("test", url, link, dry, "test", if ("tiktok.com" in link) "tiktok" else if ("instagram.com" in link) "instagram" else "youtube", acct)
        } else {
            submitCampaign("test", acct, url, caption, acct, 1, dry)
        }
        testNotice = null
        overlay.show("Kampaň (skúška${if (dry) ", dry" else ""}): ${if (r.ok) "OK" else "zlyhalo"} – ${r.reason}")
        overlay.hideAfter(8_000)
        if (!stopped) service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
    }

    /**
     * Odošle čakajúce príspevky ([AutoRun.dueSubmits]) do ich kampaní, jeden po druhom; po skončení domček.
     * Úspech = hotové; neúspech = pokus +1, po kliknutí na Submit rovno maximum (neklikať dvakrát).
     */
    fun runSubmits(subs: List<Submit>): Boolean {
        if (subs.isEmpty()) return false
        return startThread {
            var okCount = 0
            for (s in subs) {
                if (stopped) break
                val r = try {
                    submitOne(s)
                } catch (e: Exception) {
                    fail("chyba: ${e.javaClass.simpleName}: ${e.message ?: ""}")
                }
                if (r.ok) {
                    okCount++
                    Store.setSubmitDone(service, s.id)
                } else if (r.clicked) {
                    Store.setSubmitTries(service, s.id, AutoRun.MAX_SUBMIT_TRIES)
                } else if (!stopped) {
                    Store.setSubmitTries(service, s.id, Store.submitTries(service, s.id) + 1)
                }
                overlay.show("Kampane: ${s.account} (${s.platform}) – ${if (r.ok) "odoslané" else "zlyhalo: ${r.reason}"}", stopButton())
                sleepStoppable(2_000)
            }
            overlay.show("Kampane: $okCount z ${subs.size} odoslaných")
            overlay.hideAfter(6_000)
            if (!stopped) service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        }
    }

    private fun submitOne(s: Submit): SubmitResult = when (s.platform) {
        "instagram" -> submitInstagram(s)
        "youtube" -> submitYoutube(s)
        // Druhá šanca po [submitCampaigns]: odkaz sa hľadá raz, ďalší pokus spraví ďalšia kontrola.
        "tiktok" -> submitTiktok(s.id.removeSuffix("#tiktok"), s.id.substringBefore('#'), s.campaignUrl, s.caption, s.account, 1)
        else -> fail("neznáma platforma: ${s.platform}")
    }

    /** Jeden kanál: stiahnutie a najviac [EPISODE_ATTEMPTS] pokusov, každý od spustenia TikToku. */
    private fun runItem(item: Item): Outcome {
        val ep = item.episode
        // Bez vlastného naučeného postupu ide video cez zdieľanie, nie cez galériu (pozri [playShare]).
        val steps = if (Macro.hasLearned(service)) Macro.load(service) else emptyList()
        if (item.caption.isBlank()) {
            // Bez popisu (kredit hudby) sa nikdy neuverejňuje.
            Diag.save(service, "Prázdny popis", ep.channel.name, null, 0)
            return Outcome.SKIPPED
        }
        if (!download(ep)) return if (stopped) Outcome.STOPPED else Outcome.SKIPPED
        for (attempt in 1..EPISODE_ATTEMPTS) {
            if (stopped) return Outcome.STOPPED
            note = if (attempt > 1) " · pokus $attempt/$EPISODE_ATTEMPTS" else ""
            Nodes.copyToClipboard(service, item.caption)
            // Prepnutie skúša samo [SWITCH_ATTEMPTS]×; keď nezaberie, kanál ide znova až v 2. kole.
            val account = ensureAccount(ep.channel)
            if (account != Outcome.DONE) return account
            if (!openHome()) {
                if (stopped) return Outcome.STOPPED
                continue
            }
            // AI klip ide vždy cez zdieľanie: naučený postup označenie AI nezapína.
            val outcome = if (steps.isEmpty() || ep.ai) playShare(ep, Downloads.savedUri(service, ep), item.caption) else playUpload(steps, ep, item.caption)
            if (outcome != Outcome.SKIPPED) return outcome
        }
        return Outcome.SKIPPED
    }

    /** Čerstvé stiahnutie do galérie (video je potom najnovšie). Pri chybe skúša znova sama; false = kanál sa preskočí. */
    private fun download(ep: Episode): Boolean {
        val label = "⬇ ${ep.channel.name}: sťahujem video…"
        for (attempt in 1..DOWNLOAD_ATTEMPTS) {
            if (stopped) return false
            overlay.show(label, stopButton())
            try {
                var lastPercent = -2 // karta sa prekreslí len pri zmene celého percenta
                Downloads.fetchToGallery(service, ep) { percent ->
                    // Stop preruší aj rozbehnuté sťahovanie (dočasný súbor sa zmaže, galéria ostane bez zmeny).
                    if (stopped) throw IOException("zastavené")
                    if (percent != lastPercent) {
                        lastPercent = percent
                        if (percent >= 0 && !stopped) overlay.show("$label $percent %", stopButton())
                    }
                }
                overlay.show("✔ video v galérii", stopButton())
                sleepStoppable(500)
                return true
            } catch (e: Exception) {
                if (stopped) return false
                val why = e.message ?: e.javaClass.simpleName
                Log.w(RunAllReceiver.TAG, "stahovanie ${ep.fileName} ($attempt/$DOWNLOAD_ATTEMPTS): ${e.javaClass.simpleName}: $why")
                if (attempt == DOWNLOAD_ATTEMPTS) {
                    Diag.save(service, "Sťahovanie zlyhalo: $why", ep.channel.name, null, 0)
                    return false
                }
                overlay.show("Sťahovanie zlyhalo ($why) – skúsim znova o ${attempt * 10} s", stopButton())
                sleepStoppable(attempt * 10_000L)
            }
        }
        return false
    }

    // ------------------------------------------------------------------
    // Učenie
    // ------------------------------------------------------------------

    private fun learnUpload(ep: Episode, caption: String) {
        Nodes.copyToClipboard(service, caption)
        if (ensureAccount(ep.channel) != Outcome.DONE || !openHome()) {
            overlay.show("Učenie zrušené.")
            overlay.hideAfter(3_000)
            return
        }
        when (record(Recorder.Mode.UPLOAD, caption, ep.channel)) {
            Recorder.Result.POSTED -> {
                Store.setDone(service, ep.key, true)
                overlay.show("Postup uložený: ${Macro.stepsText(Macro.load(service).size)}. Video sa uverejňuje.")
                overlay.hideAfter(6_000)
            }
            Recorder.Result.SAVED -> {
                overlay.show(
                    "Postup uložený: ${Macro.stepsText(Macro.load(service).size)}.\n" +
                        "Nemá krok Uverejniť – prehrávanie sa pred uverejnením zastaví. Nauč ho znova až po Post."
                )
                overlay.hideAfter(10_000)
            }
            Recorder.Result.EMPTY -> {
                overlay.show("Nič sa nenahralo, postup sa neuložil.")
                overlay.hideAfter(5_000)
            }
            Recorder.Result.FAILED -> {
                overlay.show("Postup sa nepodarilo uložiť.")
                overlay.hideAfter(8_000)
            }
            else -> {
                overlay.show("Učenie zrušené.")
                overlay.hideAfter(3_000)
            }
        }
    }

    /** Spustí nahrávanie dotykov na hlavnom vlákne a čaká na výsledok (Stop = CANCELLED). */
    private fun record(mode: Recorder.Mode, caption: String, target: Channel?): Recorder.Result {
        val results = LinkedBlockingQueue<Recorder.Result>()
        val keys = allKeys
        main.post {
            if (stopped) {
                results.offer(Recorder.Result.CANCELLED)
                return@post
            }
            val r = Recorder(service, overlay, mode, caption, target, keys) { res ->
                recorder = null
                results.offer(res)
            }
            recorder = r
            r.start()
        }
        while (!stopped) {
            val r = results.poll(200, TimeUnit.MILLISECONDS)
            if (r != null) return r
        }
        main.post {
            recorder?.abort()
            recorder = null
        }
        return Recorder.Result.CANCELLED
    }

    // ------------------------------------------------------------------
    // Prepnutie účtu
    // ------------------------------------------------------------------

    /**
     * Zabezpečí, že v TikToku je prihlásený účet kanála [ch]. Skúša [SWITCH_ATTEMPTS]× (zakaždým od spustenia
     * TikToku); keď nič nezaberie, uloží diagnostiku s priebehom a vráti SKIPPED - nepýta sa.
     */
    private fun ensureAccount(ch: Channel): Outcome {
        val keys = Accounts.keys(ch)
        if (keys.isEmpty()) return Outcome.DONE
        val handle = ch.tiktok.ifEmpty { ch.name }
        val log = ArrayList<String>()
        for (attempt in 1..SWITCH_ATTEMPTS) {
            if (stopped) return Outcome.STOPPED
            switchOnce(ch, keys, handle, attempt, log)?.let { return it }
        }
        if (stopped) return Outcome.STOPPED
        Diag.save(service, "Nepodarilo sa prepnúť na $handle", ch.name, null, 0, Macro.loadSwitch(service), log)
        return Outcome.SKIPPED
    }

    /**
     * Jeden pokus o prepnutie: Profil → ak je účet v hlavičke, hotovo; inak tlačidlo „Switch account“, ťuk na meno
     * účtu v hlavičke (známy účet, inak stred hornej lišty) a naučená cesta. null = nepodarilo sa (priebeh v [log]).
     */
    private fun switchOnce(ch: Channel, keys: List<String>, handle: String, attempt: Int, log: MutableList<String>): Outcome? {
        val tag = if (attempt > 1) " (pokus $attempt/$SWITCH_ATTEMPTS)" else ""
        overlay.show("👤 ${ch.name}: kontrolujem účet…$tag", stopButton())
        if (!openProfile()) return if (stopped) Outcome.STOPPED else null
        var check = waitProfile(keys)
        if (stopped) return Outcome.STOPPED
        if (check.isTarget) return Outcome.DONE
        var current = check.current
        log.add("$attempt: profil, aktuálny účet ${current?.firstOrNull() ?: "neznámy"}")
        overlay.show("👤 ${ch.name}: prepínam na $handle…$tag", stopButton())

        // (1) tlačidlo "Switch account" v hornej lište
        val switchButton = pollNode(1_500L) { findInTopBar(it) { label -> SWITCH_WORDS.any { w -> label.lowercase(Locale.ROOT).contains(w) } } }
        if (switchButton != null) {
            click(switchButton)
            if (tapAccountInList(keys) && verifySwitched(ch, keys)) return Outcome.DONE
            if (stopped) return Outcome.STOPPED
            log.add("$attempt: Switch account nezabralo")
            if (!openProfile()) return if (stopped) Outcome.STOPPED else null
            check = waitProfile(keys)
            if (check.isTarget) return Outcome.DONE
            current = check.current ?: current
        }

        // (2) ťuk na meno účtu v hlavičke profilu (otvorí zoznam účtov) - nezávisí od naučenej cesty ani od účtu
        val cur = current
        val header = pollNode(1_500L) { nodes ->
            (if (cur != null) findInTopBar(nodes) { label -> Accounts.matches(label, cur) } else null) ?: findHeaderTitle(nodes)
        }
        val size = Nodes.screenSize(service)
        if (header != null) {
            click(header)
        } else if (!forbiddenAt(size.x * 0.5f, size.y * HEADER_Y)) {
            tapRel(0.5f, HEADER_Y)
        }
        if (tapAccountInList(keys) && verifySwitched(ch, keys)) return Outcome.DONE
        if (stopped) return Outcome.STOPPED
        val tapped = if (header != null) "„" + (Nodes.label(header) ?: "") + "“" else "(stred lišty)"
        log.add("$attempt: hlavička $tapped nezabrala")

        // (3) naučená cesta; učí sa len, keď ešte nie je (raz, s používateľom)
        if (!openProfile()) return if (stopped) Outcome.STOPPED else null
        if (waitProfile(keys).isTarget) return Outcome.DONE
        if (stopped) return Outcome.STOPPED
        val path = Macro.loadSwitch(service)
        if (path.isNotEmpty()) {
            if (playSwitch(path, ch, log) && verifySwitched(ch, keys)) return Outcome.DONE
            log.add("$attempt: naučená cesta nezabrala")
        } else if (attempt == 1) {
            if (record(Recorder.Mode.SWITCH, "", ch) == Recorder.Result.ACCOUNT && verifySwitched(ch, keys)) {
                return Outcome.DONE
            }
        }
        return if (stopped) Outcome.STOPPED else null
    }

    /** Meno účtu v hlavičke vlastného profilu: klikateľný text v hornej lište, približne v strede šírky. */
    private fun findHeaderTitle(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        val size = Nodes.screenSize(service)
        return nodes.firstOrNull { n ->
            val r = Nodes.bounds(n)
            n.isVisibleToUser && !r.isEmpty && Nodes.ownText(n) != null &&
                r.exactCenterY() <= size.y * TOP_BAR &&
                r.exactCenterX() >= size.x * 0.25f && r.exactCenterX() <= size.x * 0.75f &&
                Nodes.clickableAncestor(n) != null
        }
    }

    /** Spustí TikTok na domovskej stránke a ťukne na Profil (dolná lišta; inak miesto 90 %, 96 %). */
    private fun openProfile(): Boolean {
        if (!openHome()) return false
        val tab = pollNode(PROFILE_WAIT_MS, dismiss = true) { findProfileTab(it) }
        if (stopped) return false
        if (tab != null) click(tab) else tapRel(0.9f, 0.96f)
        return !stopped
    }

    /** Spustí TikTok od začiatku (domovský feed) a chvíľu počká; pri neúspechu ešte 2×. False = nejde / nevidno ho / zastavené. */
    private fun openHome(): Boolean {
        if (!AutoRun.ensureScreenOn(service)) plog("obrazovka nesvieti alebo je zamknutá")
        var tries = 1
        while (!TikTokShare.launchHome(service)) {
            if (stopped || tries++ >= 3) return false
            sleepStoppable(3_000)
        }
        sleepStoppable(START_WAIT_MS)
        if (stopped) return false
        // Bez toho by sa ťukalo naslepo do appky, ktorú služba nevidí.
        if (!ensureSeen("TikTok", { TikTokShare.launchHome(service) }) { Nodes.tiktokRoots(service) }) {
            if (!stopped) Diag.lastReason = "TikTok sa spustil, ale appka ho nevidí"
            return false
        }
        return !stopped
    }

    /**
     * Appka [name] je práve spustená; počká, kým ju služba aj vidí ([roots]). Keď mobil mimo nabíjačky spal a beh ho
     * prebudil, systém službe občas ďalej dával starý zoznam okien: bol v ňom len systemui, spustená appka nie, a celý beh
     * zlyhal (18.–25. 12. 2026). Pomoc: 1. zoznam načítať znova, 2. sledovanie okien vypnúť a appku spustiť ešte raz
     * ([launch]) – aktívne okno potom hlási priamo správca okien. Vypnuté ostáva do konca behu, zapne ho [afterRun].
     * Čo pomohlo, sa zapíše do posted.jsonl. False = appku nevidno ani tak, alebo zastavené.
     */
    private fun ensureSeen(name: String, launch: () -> Boolean, roots: () -> List<AccessibilityNodeInfo>): Boolean {
        if (awaitRoots(SEEN_WAIT_MS, roots)) return true
        if (stopped) return false
        val before = Nodes.describeWindows(service)
        plog("$name nevidno: $before")
        overlay.show("$name nevidím, načítavam okná znova…", stopButton())
        if (Nodes.isTracking(service)) {
            Nodes.reloadWindows(service)
            if (awaitRoots(SEEN_RETRY_MS, roots)) {
                seenNote("$name nevidno, pomohlo nové načítanie okien; predtým $before")
                return true
            }
            if (stopped) return false
            Nodes.trackWindows(service, false)
        }
        // Najprv domov: aktívne okno sa bez sledovania zmení, až keď sa appka ukáže nanovo.
        goHome()
        if (!stopped && launch() && awaitRoots(SEEN_WAIT_MS, roots)) {
            seenNote("$name nevidno, pomohlo vypnuté sledovanie okien; predtým $before")
            sleepStoppable(START_WAIT_MS)
            return !stopped
        }
        if (stopped) return false
        seenNote("$name nevidno, nepomohlo nič; predtým $before; teraz ${Nodes.describeWindows(service)}")
        Nodes.trackWindows(service, true)
        return false
    }

    private fun awaitRoots(timeoutMs: Long, roots: () -> List<AccessibilityNodeInfo>): Boolean {
        val start = SystemClock.uptimeMillis()
        while (!stopped) {
            if (roots().isNotEmpty()) return true
            if (SystemClock.uptimeMillis() - start >= timeoutMs) return false
            sleepStoppable(POLL_MS)
        }
        return false
    }

    private fun seenNote(text: String) {
        val line = if (simulated) "(skúška) $text" else text
        plog(line)
        Diag.appendNote(service, line)
    }

    /** Ťuk na Profil v dolnej lište: uzol s textom Profile/Profil/Me, prednostne v dolných 20 % obrazovky. */
    private fun findProfileTab(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
        val h = Nodes.screenSize(service).y
        val all = nodes.filter { n ->
            n.isVisibleToUser && listOfNotNull(Nodes.ownText(n), Nodes.ownDesc(n)).any { l -> PROFILE_LABELS.any { it.equals(l, ignoreCase = true) } }
        }
        return all.firstOrNull { Nodes.bounds(it).exactCenterY() > h * 0.8f } ?: all.firstOrNull()
    }

    /**
     * Čaká (najviac 8 s) na profil: ak je v horných 40 % účet [targetKeys], hotovo. Ak je tam iný náš účet
     * aspoň 1,5 s, vráti ho ako aktuálny.
     */
    private fun waitProfile(targetKeys: List<String>): ProfileCheck {
        val h = Nodes.screenSize(service).y
        val start = SystemClock.uptimeMillis()
        var current: List<String>? = null
        var currentSince = 0L
        while (!stopped) {
            val labels = try {
                Nodes.collect(Nodes.tiktokRoots(service))
                    .filter { it.isVisibleToUser && Nodes.bounds(it).exactCenterY() <= h * TOP_HEADER }
                    .flatMap { listOfNotNull(Nodes.ownText(it), Nodes.ownDesc(it)) }
            } catch (e: Exception) {
                emptyList()
            }
            if (labels.any { Accounts.matches(it, targetKeys) }) return ProfileCheck(true, null)
            val now = SystemClock.uptimeMillis()
            val other = channels.map { Accounts.keys(it) }
                .firstOrNull { k -> k != targetKeys && k.isNotEmpty() && labels.any { Accounts.matches(it, k) } }
            if (other != null) {
                if (current == null) {
                    current = other
                    currentSince = now
                } else if (now - currentSince >= 1_500L) {
                    return ProfileCheck(false, current)
                }
            }
            if (now - start >= PROFILE_WAIT_MS) return ProfileCheck(false, current)
            sleepStoppable(POLL_MS)
        }
        return ProfileCheck(false, current)
    }

    /** Viditeľný uzol v horných 15 % obrazovky (klikateľný alebo s klikateľným predkom), ktorého text/popis spĺňa [test]. */
    private fun findInTopBar(nodes: List<AccessibilityNodeInfo>, test: (String) -> Boolean): AccessibilityNodeInfo? {
        val h = Nodes.screenSize(service).y
        return nodes.firstOrNull { n ->
            n.isVisibleToUser &&
                listOfNotNull(Nodes.ownText(n), Nodes.ownDesc(n)).any(test) &&
                run {
                    val r = Nodes.bounds(n)
                    !r.isEmpty && r.exactCenterY() <= h * TOP_BAR
                } &&
                Nodes.clickableAncestor(n) != null
        }
    }

    /** Hľadá (najviac 5 s) cieľový účet kdekoľvek (zoznam účtov) a ťukne naň. */
    private fun tapAccountInList(keys: List<String>): Boolean {
        val node = pollNode(LIST_WAIT_MS) { Nodes.findAccount(it, keys) } ?: return false
        return click(node)
    }

    /** Po ťuku na účet: počká, kým sa TikTok prepne (najviac 10 s na lištu), ťukne na Profil a overí hlavičku. */
    private fun verifySwitched(ch: Channel, keys: List<String>): Boolean {
        if (stopped) return false
        overlay.show("👤 ${ch.name}: overujem účet…", stopButton())
        sleepStoppable(AFTER_ACCOUNT_TAP_MS)
        val tab = pollNode(SWITCH_WAIT_MS, dismiss = true) { findProfileTab(it) }
        if (stopped) return false
        if (tab != null) click(tab) else tapRel(0.9f, 0.96f)
        return waitProfile(keys).isTarget
    }

    /** Prehrá naučenú cestu prepnutia účtu (od profilu); krok ACCOUNT vyberie účet kanála [ch]. Chyba ide do [log]. */
    private fun playSwitch(path: List<Step>, ch: Channel, log: MutableList<String>): Boolean {
        for ((i, step) in path.withIndex()) {
            if (stopped) return false
            overlay.show("👤 ${ch.name}: prepínam účet – krok ${i + 1}/${path.size}", stopButton())
            sleepStoppable(gapFor(step))
            val optional = isOptional(step)
            val screenOk = awaitScreen(step, if (optional) OPTIONAL_TIMEOUT_MS else SCREEN_TIMEOUT_MS, dismiss = !optional)
            if (optional) {
                if (screenOk) act(step, ch, "", optional = true)
                continue
            }
            if (!screenOk || act(step, ch, "") != StepResult.OK) {
                log.add("cesta: krok ${i + 1} sa nenašiel – ${Macro.describe(step)}")
                return false
            }
        }
        return !stopped
    }

    // ------------------------------------------------------------------
    // Odoslanie príspevku do kampane Content Rewards (Chrome)
    // ------------------------------------------------------------------

    /** [clicked] = už sa kliklo na odosielacie tlačidlo (výsledok neistý): ten istý príspevok sa už nikdy nesmie odoslať znova. */
    private class SubmitResult(val ok: Boolean, val reason: String, val retry: Boolean = false, val clicked: Boolean = false)

    /** Dlaždica príspevku v dialógu „Choose clips“: [text] je s normalizovanými medzerami. */
    private class Tile(val node: AccessibilityNodeInfo, val text: String, val checked: Boolean)

    /** Na odosielacie tlačidlo sa v aktuálnom pokuse už kliklo (pre výsledok po výnimke). */
    @Volatile
    private var clickedSubmit = false

    private fun clog(msg: String) {
        Log.i(RunAllReceiver.TAG, "kampan: $msg")
    }

    private fun fail(reason: String, retry: Boolean = false, clicked: Boolean = false): SubmitResult {
        clog("zlyhalo: $reason")
        return SubmitResult(false, reason, retry, clicked)
    }

    /**
     * Po 60 s (Content Rewards musí príspevok zbadať) odošle každú položku do jej kampane; výsledok ide do submitted.jsonl.
     * Zavretá kampaň sa vynechá. Čo sa nepodarí, skúsia ďalšie kontroly cez lokálny záznam ([PhonePosts.addLocalSubmit]).
     */
    private fun submitCampaigns(all: List<Item>) {
        val items = all.filter { item ->
            val ep = item.episode
            val url = ep.campaignUrl ?: return@filter false
            val closed = Repo.campaignOpen(url) == false
            if (closed) AutoRun.noteClosed(service, PhonePosts.key(ep, PhonePosts.TIKTOK), ep.channel.slug, url, PhonePosts.TIKTOK)
            !closed
        }
        if (items.isEmpty()) return
        overlay.show("Kampaň: čakám 60 s, kým Content Rewards zbadá príspevky…", stopButton())
        sleepStoppable(CAMPAIGN_FIRST_WAIT_MS)
        for (item in items) {
            if (stopped) return
            val ep = item.episode
            val acct = ep.channel.tiktok.ifEmpty { ep.channel.name }.trim().removePrefix("@")
            val url = ep.campaignUrl ?: continue
            val r = submitTiktok(ep.key, ep.channel.slug, url, item.caption, acct)
            // Ten istý odkaz má aj lokálny záznam: odoslaný (alebo po kliknutí na Submit) sa už neskúša.
            val id = PhonePosts.key(ep, PhonePosts.TIKTOK)
            if (r.ok) Store.setSubmitDone(service, id)
            else if (r.clicked) Store.setSubmitTries(service, id, AutoRun.MAX_SUBMIT_TRIES)
            if (stopped) return
            overlay.show("Kampaň: ${ep.channel.name} – ${if (r.ok) "odoslané" else "zlyhalo: ${r.reason}"}", stopButton())
            sleepStoppable(2_000)
        }
    }

    /**
     * TikTok: Content Rewards od decembra nové príspevky v dialógu neukazuje, preto sa odkaz nájde na verejnej
     * stránke účtu (embed) a vloží do poľa ako pri YouTube. Hľadá sa najviac [attempts] ráz po 60 s.
     */
    private fun submitTiktok(key: String, channel: String, url: String, caption: String, acct: String, attempts: Int = CAMPAIGN_ATTEMPTS): SubmitResult {
        val id = "$key#tiktok"
        var link: String? = null
        for (attempt in 1..attempts) {
            if (stopped) break
            link = try {
                Repo.findTiktokVideo(acct, caption)
            } catch (e: Exception) {
                clog("$channel: TikTok embed zlyhal: ${e.javaClass.simpleName}: ${e.message}")
                null
            }
            if (link != null || attempt == attempts) break
            overlay.show("Kampaň: $channel – video ešte nie je na profile, čakám 60 s ($attempt/$attempts)…", stopButton())
            sleepStoppable(CAMPAIGN_RETRY_WAIT_MS)
        }
        if (link == null) {
            val r = fail(if (stopped) "zastavené" else "odkaz na TikTok video sa na profile nenašiel")
            Diag.appendSubmitted(service, key, channel, url, false, r.reason, false, id, "tiktok")
            return r
        }
        return submitLink(key, url, link, false, id, "tiktok", channel)
    }

    /**
     * Odošle jeden príspevok do kampane; najviac [attempts] pokusov (opakuje sa len, keď dlaždica ešte nie je v zozname).
     * [dry] = všetko po kontrolu pred klikom, tlačidlo odoslania sa nestlačí. Výsledok sa zapíše do submitted.jsonl.
     */
    private fun submitCampaign(
        key: String, channel: String, url: String, caption: String, account: String, attempts: Int, dry: Boolean,
        id: String? = null, platform: String? = null,
    ): SubmitResult {
        val prefix = captionPrefix(caption)
        val acct = account.trim().removePrefix("@").lowercase(Locale.ROOT)
        var r = when {
            !url.startsWith(CAMPAIGN_PREFIX) -> fail("adresa kampane nie je povolená")
            prefix.isEmpty() -> fail("prázdny popis")
            acct.isEmpty() -> fail("chýba účet TikToku")
            else -> SubmitResult(false, "nespustené")
        }
        if (url.startsWith(CAMPAIGN_PREFIX) && prefix.isNotEmpty() && acct.isNotEmpty()) {
            for (attempt in 1..attempts) {
                if (stopped) {
                    r = fail("zastavené")
                    break
                }
                clog("$channel: pokus $attempt/$attempts${if (dry) " (dry)" else ""}")
                clickedSubmit = false
                r = try {
                    submitOnce(channel, url, prefix, acct, dry, caption, platform)
                } catch (e: Exception) {
                    fail("chyba: ${e.javaClass.simpleName}: ${e.message ?: ""}", clicked = clickedSubmit)
                }
                if (r.ok || !r.retry || attempt == attempts) break
                overlay.show("Kampaň: $channel – dlaždica ešte nie je, čakám 60 s ($attempt/$attempts)…", stopButton())
                sleepStoppable(CAMPAIGN_RETRY_WAIT_MS)
            }
        }
        clog("$channel: výsledok ok=${r.ok} ${r.reason}")
        Diag.appendSubmitted(service, key, channel, url, r.ok, r.reason, dry, id, platform)
        return r
    }

    /** Prvých 40 znakov popisu s normalizovanými medzerami (nerozseknutý surogátový pár). */
    private fun captionPrefix(caption: String): String {
        var p = norm(caption).take(40)
        if (p.isNotEmpty() && p.last().isHighSurrogate()) p = p.dropLast(1)
        return p
    }

    private fun norm(s: String): String = s.replace(WHITESPACE, " ").trim()

    private fun cls(n: AccessibilityNodeInfo): String? = n.className?.toString()

    private fun txt(n: AccessibilityNodeInfo): String? = Nodes.ownText(n) ?: Nodes.ownDesc(n)

    private fun chromeNodes(): List<AccessibilityNodeInfo> = try {
        Nodes.collectFresh(Nodes.chromeRoots(service))
    } catch (e: Exception) {
        emptyList()
    }

    /** Ako [pollNode], ale nad oknami Chrome. */
    private fun <T : Any> pollChrome(timeoutMs: Long, find: (List<AccessibilityNodeInfo>) -> T?): T? {
        val start = SystemClock.uptimeMillis()
        while (!stopped) {
            val r = try {
                find(chromeNodes())
            } catch (e: Exception) {
                null
            }
            if (r != null) return r
            if (SystemClock.uptimeMillis() - start >= timeoutMs) return null
            sleepStoppable(POLL_MS)
        }
        return null
    }

    /** Uzol má nenulové hranice, ktoré aspoň sčasti ležia na obrazovke (strom Chrome má veľa uzlov [0,0][0,0] alebo pod okrajom). */
    private fun onScreen(n: AccessibilityNodeInfo): Boolean {
        val size = Nodes.screenSize(service)
        val r = Nodes.bounds(n)
        return !r.isEmpty && r.width() > 0 && r.height() > 0 && r.bottom > 0 && r.top < size.y && r.right > 0 && r.left < size.x
    }

    private fun isSubmitClipButton(n: AccessibilityNodeInfo): Boolean =
        cls(n) == CLS_BUTTON && Nodes.ownText(n) == "Submit clip" && onScreen(n)

    private fun hasChooseClips(nodes: List<AccessibilityNodeInfo>): Boolean =
        nodes.any { txt(it)?.contains("Choose clips") == true }

    /** Dialóg odosielania je otvorený (stav „Choose clips“ aj „No new clips yet“): je v ňom CheckBox „I've read the requirements“. */
    private fun hasDialog(nodes: List<AccessibilityNodeInfo>): Boolean = findRequirementsBox(nodes) != null

    /** Dlaždice príspevkov: ToggleButton s textom obsahujúcim „, @“ a „Posted“ (filtre All, @účet N sú iné ToggleButtony). */
    private fun readTiles(nodes: List<AccessibilityNodeInfo>): List<Tile> = nodes.mapNotNull { n ->
        if (cls(n) != CLS_TOGGLE) return@mapNotNull null
        val t = txt(n) ?: return@mapNotNull null
        // do 2. 12.: „popis, @účet, Posted …“; od 3. 12.: „26 min left @účet popis“
        val old = t.contains(", @") && t.contains("Posted")
        if (!old && !(t.contains("@") && MIN_LEFT.containsMatchIn(t))) return@mapNotNull null
        Tile(n, norm(t), n.isChecked)
    }

    private val MIN_LEFT = Regex("""\d+\s*(min|sec|m|s)\w*\s*left""", RegexOption.IGNORE_CASE)

    /** Nový tvar dlaždice: za „@“ ide účet a hneď za ním popis; vráti popis, keď účet sedí presne, inak null. */
    private fun tileBody(t: Tile, acct: String): String? {
        if (!MIN_LEFT.containsMatchIn(t.text)) return null
        val rest = t.text.substringAfter('@', "")
        if (!rest.lowercase(Locale.ROOT).startsWith(acct)) return null
        return rest.substring(acct.length).trim()
    }

    /** Cieľová dlaždica: text začína popisom (prvých 40 znakov) a obsahuje „, @účet,“. */
    private fun isTarget(t: Tile, prefix: String, acct: String): Boolean =
        (t.text.startsWith(prefix) && t.text.lowercase(Locale.ROOT).contains(", @$acct,")) ||
            tileBody(t, acct)?.startsWith(prefix) == true

    /**
     * Viac dlaždíc s rovnakým začiatkom popisu a účtom (TikTok aj Instagram majú pri chatdiff ten istý handle):
     * 1) názov platformy v texte dlaždice, 2) najdlhšia zhoda s celým popisom, 3) pri TikToku dlaždica bez „twitch.tv“
     * (popis na Instagrame má navyše „Clip from twitch.tv/…“). Inak vráti všetky a odoslanie zlyhá ako doteraz.
     */
    private fun narrowTiles(c: List<Tile>, caption: String, platform: String?): List<Tile> {
        if (c.size <= 1) return c
        val p = (platform ?: "tiktok").lowercase(Locale.ROOT)
        val byPlat = c.filter { it.text.lowercase(Locale.ROOT).contains(p) }
        if (byPlat.size == 1) return byPlat
        val full = norm(caption).lowercase(Locale.ROOT)
        if (full.isNotEmpty()) {
            fun common(t: Tile): Int {
                var a = t.text.lowercase(Locale.ROOT)
                val at = a.indexOf(full.take(20))                 // nový tvar: popis nie je na začiatku textu dlaždice
                if (at > 0) a = a.substring(at)
                var i = 0
                while (i < a.length && i < full.length && a[i] == full[i]) i++
                return i
            }
            val scored = c.map { it to common(it) }
            val best = scored.maxOf { it.second }
            val top = scored.filter { it.second == best }.map { it.first }
            if (top.size == 1) return top
        }
        if (p == "tiktok" && !full.contains("twitch.tv")) {
            val plain = c.filter { !it.text.contains("twitch.tv", ignoreCase = true) }
            if (plain.size == 1) return plain
        }
        return c
    }

    private fun findRequirementsBox(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? =
        nodes.firstOrNull { cls(it) == CLS_CHECKBOX && txt(it)?.contains("read the requirements", ignoreCase = true) == true }
            // od 3. 12. je CheckBox bez textu a veta je v susednom TextView
            ?: nodes.firstOrNull { cls(it) == CLS_CHECKBOX && txt(it).isNullOrBlank() }
                ?.takeIf { nodes.any { n -> cls(n) == CLS_TEXTVIEW && txt(n)?.contains("read the requirements", ignoreCase = true) == true } }

    /** Ťuk na uzol: ACTION_CLICK, ak ho uzol neprijme, gesto do stredu (nikdy oboje). */
    private fun tap(node: AccessibilityNodeInfo): Boolean {
        val done = try {
            node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (e: Exception) {
            false
        }
        return done || click(node)
    }

    private fun closeDialog() {
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        sleepStoppable(1_000)
    }

    /** Dialóg je otvorený: každé zlyhanie ho zatvorí (BACK). */
    private fun failClosing(reason: String, retry: Boolean = false, clicked: Boolean = false): SubmitResult {
        closeDialog()
        return fail(reason, retry, clicked)
    }

    private fun describeTiles(tiles: List<Tile>): String =
        tiles.joinToString(" | ") { "${if (it.checked) "[x]" else "[ ]"} ${it.text.take(70)}" }

    /** a) a b): otvorí kampaň v Chrome a ťukne na „Submit clip“; null = dialóg sa otvára, inak zlyhanie. */
    private fun openCampaignDialog(label: String, url: String): SubmitResult? {
        // a) otvoriť adresu v Chrome
        overlay.show("Kampaň: $label – otváram kampaň v Chrome…", stopButton())
        if (!AutoRun.ensureScreenOn(service)) plog("obrazovka nesvieti alebo je zamknutá")
        var error = ""
        fun startChrome(): Boolean = try {
            service.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).setPackage(CHROME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        } catch (e: Exception) {
            error = e.javaClass.simpleName
            false
        }
        if (!startChrome()) return fail("Chrome sa nespustil: $error")
        // Keď Chrome nevidno ani potom, zistí to hľadanie tlačidla nižšie.
        ensureSeen("Chrome", { startChrome() }) { Nodes.chromeRoots(service) }

        // b) tlačidlo „Submit clip“ (kým je otvorený starý dialóg, nehľadá sa: bolo by to odosielacie tlačidlo dialógu)
        val open = pollChrome(SUBMIT_BUTTON_WAIT_MS) { nodes ->
            if (hasDialog(nodes)) null else nodes.firstOrNull { isSubmitClipButton(it) }
        }
        if (open == null) {
            if (stopped) return fail("zastavené")
            val nodes = chromeNodes()
            return when {
                nodes.any { txt(it) == "Join Campaign" } -> fail("neprihlásený / nie v kampani (Join Campaign)")
                hasDialog(nodes) -> fail("dialóg bol už otvorený")
                else -> fail("tlačidlo Submit clip sa neukázalo")
            }
        }
        // 25. 11.: the Kai Cenat pool stopped taking clips; the page says "Submissions closed" and the button does nothing
        sleepStoppable(1_500)
        if (chromeNodes().any { t -> txt(t)?.let { it.contains("Submissions closed", true) || it.contains("isn't taking new clips", true) } == true }) {
            return fail("kampaň je uzavretá (Submissions closed)")
        }
        overlay.show("Kampaň: $label – otváram výber klipov…", stopButton())
        tap(open)
        return passNotice(label)
    }

    /**
     * Niektoré kampane (27. 12. BOXABL) ukážu pred dialógom pokyn „Before you submit“ s tlačidlom „Hold to confirm“ (podržať 1 s).
     * Potvrdí sa len text, ktorý sme čítali ([Repo.fetchNotices]); pri inom sa nič nepotvrdí a text je v dôvode zlyhania.
     * null = ide sa ďalej (či sa dialóg naozaj otvoril, zistí volajúci).
     */
    private fun passNotice(label: String): SubmitResult? {
        fun holdButton(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? =
            nodes.firstOrNull { cls(it) == CLS_BUTTON && txt(it) == "Hold to confirm" && onScreen(it) }
        fun plain(s: String): String = s.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

        val first = pollChrome(CHOOSE_WAIT_MS) { holdButton(it) ?: findRequirementsBox(it) } ?: return null
        if (cls(first) != CLS_BUTTON) return null
        sleepStoppable(1_200)                                        // okno sa ešte vysúva
        val text = noticeText(chromeNodes())
        clog("$label: pokyn pred odoslaním: $text")
        val known = (Repo.fetchNotices(service) + listOfNotNull(testNotice)).map { plain(it) }
        if (text.isEmpty() || plain(text) !in known) return failClosing("kampaň chce potvrdiť pokyn, ktorý sme nečítali: ${text.take(200)}")
        overlay.show("Kampaň: $label – potvrdzujem pokyn kampane…", stopButton())
        for (ms in longArrayOf(HOLD_MS, 2 * HOLD_MS)) {
            if (stopped) return failClosing("zastavené")
            pressNode(holdButton(chromeNodes()) ?: break, ms)
            if (pollChrome(6_000L) { findRequirementsBox(it) } != null) break
        }
        return null
    }

    /** Text pokynu: uzly medzi nadpisom „Before you submit“ a vetou „Hold the button…“, bez riadka „Updated …“. */
    private fun noticeText(nodes: List<AccessibilityNodeInfo>): String {
        val from = nodes.indexOfFirst { txt(it) == "Before you submit" }
        if (from < 0) return ""
        return nodes.drop(from + 1).mapNotNull { txt(it)?.trim() }
            .takeWhile { !it.startsWith("Hold ") }
            .filter { it.isNotEmpty() && !it.startsWith("Updated ") }
            .distinct().joinToString(" ") { norm(it) }
    }

    /** Zaškrtne „I've read the requirements“; null = zaškrtnuté, inak dôvod zlyhania. */
    private fun tickRequirements(): String? {
        var box = pollChrome(5_000L) { findRequirementsBox(it) } ?: return "políčko requirements sa nenašlo"
        if (!box.isChecked) {
            try {
                box.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (e: Exception) {
            }
            sleepStoppable(700)
            val now = chromeNodes()
            box = findRequirementsBox(now) ?: return "políčko requirements zmizlo"
            if (!box.isChecked) {
                // políčko má len ~9×8 px: ťuk gestom na stred susedného textu
                val labelNode = now.firstOrNull {
                    cls(it) == CLS_TEXTVIEW && txt(it)?.contains("read the requirements", ignoreCase = true) == true && onScreen(it)
                }
                if (labelNode != null) {
                    click(labelNode)
                    sleepStoppable(700)
                }
            }
        }
        return null
    }

    /** Jeden pokus o odoslanie podľa postupu a) až i). */
    private fun submitOnce(
        label: String, url: String, prefix: String, acct: String, dry: Boolean,
        caption: String = "", platform: String? = null,
    ): SubmitResult {
        openCampaignDialog(label, url)?.let { return it }

        // c) dialóg „Choose clips“
        // od 3. 12. sa dialóg volá „Submit“; nadpis sa berie len vtedy, keď je v dialógu aj pole požiadaviek
        val chooseNode = pollChrome(CHOOSE_WAIT_MS) { nodes ->
            nodes.firstOrNull { txt(it)?.contains("Choose clips") == true }
                ?: nodes.firstOrNull { cls(it) == CLS_TEXTVIEW && txt(it) == "Submit" && onScreen(it) }?.takeIf { hasDialog(nodes) && readTiles(nodes).isNotEmpty() }
        }
        if (chooseNode == null) {
            // 23. 11.: dialóg sa často otvorí v stave „No new clips yet“ (príspevok ešte nezaindexovaný) alebo pomaly;
            // oboje sa opraví samo, preto nový pokus o 60 s namiesto konečného zlyhania.
            return if (hasDialog(chromeNodes())) failClosing("dialóg bez klipov (No new clips yet)", retry = true)
            else fail("dialóg Choose clips sa neotvoril", retry = true)
        }
        // d) dlaždice (môžu sa načítať s oneskorením)
        pollChrome(10_000L) { nodes -> readTiles(nodes).takeIf { it.isNotEmpty() } }
            ?: return failClosing("v dialógu nie sú žiadne dlaždice", retry = true)

        // e) práve jedna cieľová dlaždica
        val first = readTiles(chromeNodes())
        val cands = first.filter { isTarget(it, prefix, acct) }
        if (cands.isEmpty()) return failClosing("dlaždica príspevku sa nenašla (${first.size} dlaždíc)", retry = true)
        val targets = narrowTiles(cands, caption, platform)
        if (targets.size > 1) {
            for (t in targets) clog("$label: kandidát: ${t.text.take(200)}")
            return failClosing("zhoduje sa viac dlaždíc (${targets.size})")
        }
        val chosen = targets[0].text
        clog("$label: cieľová dlaždica: ${chosen.take(120)}")

        // f) výber: cieľová zaškrtnutá, všetky ostatné nie (po každom kliku nový strom)
        overlay.show("Kampaň: $label – vyberám príspevok…", stopButton())
        for (i in 1..12) {
            if (stopped) return failClosing("zastavené")
            val tiles = readTiles(chromeNodes())
            val bad = tiles.firstOrNull { (it.text == chosen) != it.checked } ?: break
            tap(bad.node)
            sleepStoppable(700)
        }

        // g) začiarkavacie políčko „I've read the requirements“
        tickRequirements()?.let { return failClosing(it) }

        // h) tvrdá kontrola z čerstvého stromu tesne pred kliknutím (výber, políčko, tlačidlo)
        val nodes = chromeNodes()
        val tiles = readTiles(nodes)
        val finalTargets = tiles.filter { isTarget(it, prefix, acct) }
        val checked = tiles.filter { it.checked }
        val checkbox = findRequirementsBox(nodes)
        val tileState = "dlaždíc ${tiles.size}, zaškrtnutých ${checked.size}: ${describeTiles(tiles)}"
        clog("$label: $tileState; checkbox=${checkbox?.isChecked}")
        if (finalTargets.size != 1) return failClosing("po výbere nie je práve jedna cieľová dlaždica (${finalTargets.size})")
        if (checked.size != 1 || !isTarget(checked[0], prefix, acct)) return failClosing("výber nesedí: $tileState")
        if (checkbox?.isChecked != true) return failClosing("políčko requirements nie je zaškrtnuté")
        if (nodes.any { txt(it)?.let { t -> SUBMIT_N_CLIPS.matches(t) } == true }) return failClosing("vybrané je viac klipov (Submit N clips)")
        val submit = nodes.filter { isSubmitClipButton(it) }.maxByOrNull { Nodes.bounds(it).top }
            ?: return failClosing("tlačidlo Submit clip v dialógu sa nenašlo")
        val chooseBottom = Nodes.bounds(chooseNode).bottom
        if (chooseBottom > 0 && Nodes.bounds(submit).top <= chooseBottom) return failClosing("tlačidlo Submit clip nie je v dialógu")
        if (!submit.isEnabled) return failClosing("tlačidlo Submit clip je neaktívne")

        if (dry) {
            clog("$label: dry – kontroly prešli, neodosielam")
            closeDialog()
            return SubmitResult(true, "dry: kontroly prešli ($tileState)")
        }

        // i) odoslať (jedno kliknutie) a počkať na zavretie dialógu / „submitted“
        overlay.show("Kampaň: $label – odosielam…", stopButton())
        clickedSubmit = true
        tap(submit)
        val start = SystemClock.uptimeMillis()
        while (!stopped && SystemClock.uptimeMillis() - start < RESULT_WAIT_MS) {
            sleepStoppable(500)
            val now = chromeNodes()
            if (now.isEmpty()) continue
            // len zavretie dialógu: text „submitted“ je v dialógu vždy („N posts can't be submitted“)
            if (!hasDialog(now)) {
                return SubmitResult(true, "odoslané")
            }
        }
        if (stopped) return failClosing("zastavené po kliknutí na Submit (výsledok neznámy)", clicked = true)
        val errors = chromeNodes().mapNotNull { txt(it) }.filter { t ->
            listOf("error", "invalid", "already", "must", "fail", "unable", "limit", "not eligible", "required").any { t.contains(it, ignoreCase = true) }
        }.distinct().take(5)
        return failClosing("dialóg sa nezavrel; texty: ${errors.joinToString(" / ").ifEmpty { "(žiadne)" }}", clicked = true)
    }

    // ------------------------------------------------------------------
    // YouTube: odkaz sa vkladá do poľa v dialógu (Content Rewards YouTube príspevky nenačíta)
    // ------------------------------------------------------------------

    private val YT_SHORT_PREFIX = "https://www.youtube.com/shorts/"
    private val IG_REEL_LINK = Regex("https://www\\.instagram\\.com/reel/[A-Za-z0-9_-]{5,40}/?")

    /** Odkaz, ktorý [submitLinkOnce] prečítal z poľa po vložení zo schránky (do logu). */
    @Volatile
    private var pastedLink = ""
    private val LINK_PREFIXES = listOf(YT_SHORT_PREFIX, "https://www.tiktok.com/@", "https://www.instagram.com/reel/")
    private val SIGNAL_TEXT = "Posted within the last 30 minutes"
    private val STATIC_TEXTS = listOf("Choose clips", "No new clips yet", "Submit clip", SIGNAL_TEXT, "read the requirements", "can't be submitted")

    /** Nájde odkaz v RSS alebo na stránke kanála a odošle ho do kampane; výsledok ide do submitted.jsonl. */
    private fun submitYoutube(s: Submit): SubmitResult {
        val channelId = s.ytChannelId
        val wanted = s.title ?: s.caption
        val acct = s.account.removePrefix("@")
        val found = try {
            if (channelId == null) null else Repo.findYoutubeShort(channelId, wanted)
        } catch (e: Exception) {
            clog("${s.id}: hľadanie odkazu zlyhalo: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
        if (found == null) {
            val r = fail(if (channelId == null) "chýba yt_channel_id" else "odkaz na YouTube Short sa nenašiel v RSS ani na stránke kanála")
            Diag.appendSubmitted(service, s.id, acct, s.campaignUrl, false, r.reason, false, s.id, "youtube")
            return r
        }
        clog("${s.id}: odkaz ukázal zdroj ${found.source}")
        if (found.source != Repo.SOURCE_FEED) Diag.appendNote(service, "${s.id}: odkaz ukázala ${found.source}, RSS ešte nie")
        return submitLink(s.id, s.campaignUrl, found.url, false, s.id, "youtube", acct)
    }

    /** Odošle odkaz [link] do kampane [url] (len https://www.youtube.com/shorts/…); [dry] = bez kliknutia na odoslanie. */
    private fun submitLink(label: String, url: String, link: String, dry: Boolean, id: String, platform: String, account: String): SubmitResult {
        clickedSubmit = false
        val r = when {
            !url.startsWith(CAMPAIGN_PREFIX) -> fail("adresa kampane nie je povolená")
            LINK_PREFIXES.none { link.startsWith(it) } -> fail("odkaz nie je YouTube Short, TikTok video ani Instagram reel")
            else -> try {
                clog("$label: $platform $link${if (dry) " (dry)" else ""}")
                submitLinkOnce(label, url, link, dry)
            } catch (e: Exception) {
                fail("chyba: ${e.javaClass.simpleName}: ${e.message ?: ""}", clicked = clickedSubmit)
            }
        }
        clog("$label: výsledok ok=${r.ok} ${r.reason}")
        Diag.appendSubmitted(service, id, account, url, r.ok, r.reason, dry, id, platform, link)
        return r
    }

    private fun dialogHeading(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? = nodes.firstOrNull { n ->
        val t = txt(n)
        t != null && (t.contains("Choose clips") || t.contains("No new clips yet") || (t == "Submit" && cls(n) == CLS_TEXTVIEW)) && onScreen(n)
    }

    /** EditText v dialógu: pod nadpisom dialógu a nikdy nie adresný riadok Chrome (hore, y < 230). */
    private fun dialogEdits(nodes: List<AccessibilityNodeInfo>): List<AccessibilityNodeInfo> {
        val minTop = maxOf(230, dialogHeading(nodes)?.let { Nodes.bounds(it).top } ?: 0)
        return nodes.filter { cls(it) == "android.widget.EditText" && onScreen(it) && Nodes.bounds(it).top >= minTop }
    }

    /** Z čerstvého stromu: (text poľa == odkaz, objavil sa signál „Posted within the last 30 minutes“). */
    private fun linkState(link: String): Pair<Boolean, Boolean> {
        val nodes = chromeNodes()
        val edit = dialogEdits(nodes).singleOrNull()
        val textOk = edit != null && Nodes.ownText(edit)?.let { norm(it) } == link
        val signal = nodes.any { cls(it) == CLS_TEXTVIEW && txt(it)?.contains(SIGNAL_TEXT, ignoreCase = true) == true }
        return textOk to signal
    }

    private fun setText(node: AccessibilityNodeInfo, text: String) {
        val args = android.os.Bundle()
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        try {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (e: Exception) {
        }
    }

    /** BACK (klávesnica alebo dialóg); ak dialóg ostal otvorený, ešte jeden BACK. */
    private fun closeKeyboardAndDialog() {
        closeDialog()
        if (hasDialog(chromeNodes())) closeDialog()
    }

    private fun ytFail(reason: String, clicked: Boolean = false): SubmitResult {
        closeKeyboardAndDialog()
        return fail(reason, false, clicked)
    }

    /** Jeden pokus o odoslanie odkazu YouTube podľa postupu b) až g). */
    private fun submitLinkOnce(label: String, url: String, linkIn: String?, dry: Boolean): SubmitResult {
        openCampaignDialog(label, url)?.let { return it }

        // dialóg je otvorený (Choose clips aj No new clips yet): rozpozná sa podľa CheckBoxu requirements
        pollChrome(CHOOSE_WAIT_MS) { findRequirementsBox(it) } ?: return fail("dialóg sa neotvoril")
        sleepStoppable(1_500)

        // c) odznačiť všetky dlaždice
        for (i in 1..12) {
            if (stopped) return ytFail("zastavené")
            val on = readTiles(chromeNodes()).firstOrNull { it.checked } ?: break
            tap(on.node)
            sleepStoppable(700)
        }
        if (readTiles(chromeNodes()).any { it.checked }) return ytFail("dlaždice sa nepodarilo odznačiť")

        // d) odkaz do poľa
        overlay.show("Kampaň: $label – vkladám odkaz…", stopButton())
        fun freshEdit(): AccessibilityNodeInfo? = dialogEdits(chromeNodes()).singleOrNull()
        val before = linkState("")
        clog("$label: signál pred vložením=${before.second}")
        // [linkIn] == null: odkaz je v schránke (Instagram) – vloží sa, prečíta z poľa a očistí od parametrov
        val link = linkIn ?: run {
            val p0 = freshEdit() ?: return ytFail("pole na odkaz sa nenašlo alebo ich je viac")
            try {
                p0.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                p0.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (e: Exception) {
            }
            sleepStoppable(700)
            val p1 = freshEdit() ?: return ytFail("pole na odkaz sa nenašlo alebo ich je viac")
            try {
                p1.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (e: Exception) {
            }
            sleepStoppable(1_500)
            val raw = freshEdit()?.let { Nodes.ownText(it) }?.let { norm(it) } ?: ""
            val clean = raw.substringBefore('?')
            if (!IG_REEL_LINK.matches(clean)) return ytFail("zo schránky neprišiel odkaz na reel (v poli: ${raw.take(50)})")
            pastedLink = clean
            clog("$label: zo schránky $clean")
            clean
        }
        val edit = freshEdit() ?: return ytFail("pole na odkaz sa nenašlo alebo ich je viac")
        setText(edit, link)
        sleepStoppable(1_500)
        var state = linkState(link)
        if (!(state.first && state.second)) {
            clog("$label: SET_TEXT nestačil (text=${state.first}, signál=${state.second}), skúšam vloženie zo schránky")
            val e2 = freshEdit() ?: return ytFail("pole odkaz neprijalo")
            try {
                e2.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                e2.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } catch (e: Exception) {
            }
            sleepStoppable(500)
            val e3 = freshEdit() ?: return ytFail("pole odkaz neprijalo")
            setText(e3, "")
            Nodes.copyToClipboard(service, link)
            sleepStoppable(400)
            try {
                e3.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            } catch (e: Exception) {
            }
            sleepStoppable(1_500)
            state = linkState(link)
        }
        if (!(state.first && state.second)) return ytFail("pole odkaz neprijalo (text=${state.first}, signál=${state.second})")

        // f) zaškrtnúť requirements a tvrdá kontrola z jedného čerstvého stromu
        tickRequirements()?.let { return ytFail(it) }
        val nodes = chromeNodes()
        val tiles = readTiles(nodes)
        val edits = dialogEdits(nodes)
        val checkbox = findRequirementsBox(nodes)
        clog("$label: dlaždíc ${tiles.size}, zaškrtnutých ${tiles.count { it.checked }}; polí ${edits.size}; checkbox=${checkbox?.isChecked}")
        if (tiles.any { it.checked }) return ytFail("dlaždica je zaškrtnutá")
        if (edits.size != 1 || Nodes.ownText(edits[0])?.let { norm(it) } != link) return ytFail("pole nemá odkaz")
        if (checkbox?.isChecked != true) return ytFail("políčko requirements nie je zaškrtnuté")
        if (nodes.any { txt(it)?.let { t -> SUBMIT_N_CLIPS.matches(t) } == true }) return ytFail("zobrazuje sa Submit N clips")
        val submit = nodes.filter { isSubmitClipButton(it) }.maxByOrNull { Nodes.bounds(it).top }
            ?: return ytFail("tlačidlo Submit clip v dialógu sa nenašlo")
        val headBottom = dialogHeading(nodes)?.let { Nodes.bounds(it).bottom } ?: 0
        if (headBottom > 0 && Nodes.bounds(submit).top <= headBottom) return ytFail("tlačidlo Submit clip nie je v dialógu")
        if (!submit.isEnabled) return ytFail("tlačidlo Submit clip je neaktívne")

        if (dry) {
            clog("$label: dry – kontroly prešli (pole=$link, signál=${state.second}), neodosielam")
            closeKeyboardAndDialog()
            return SubmitResult(true, "dry: kontroly prešli (odkaz $link)")
        }

        // g) odoslať (jedno kliknutie); úspech = dialóg zmizol
        overlay.show("Kampaň: $label – odosielam…", stopButton())
        clickedSubmit = true
        tap(submit)
        val start = SystemClock.uptimeMillis()
        while (!stopped && SystemClock.uptimeMillis() - start < RESULT_WAIT_MS) {
            sleepStoppable(500)
            val now = chromeNodes()
            if (now.isEmpty()) continue
            if (!hasDialog(now)) return SubmitResult(true, "odoslané")
        }
        if (stopped) return ytFail("zastavené po kliknutí na Submit (výsledok neznámy)", clicked = true)
        val texts = chromeNodes().filter { onScreen(it) }.mapNotNull { txt(it) }.map { norm(it) }.filter { t ->
            t.length <= 200 && t != link && STATIC_TEXTS.none { t.contains(it, ignoreCase = true) } &&
                !(t.contains(", @") && t.contains("Posted"))
        }.distinct().take(6).map { it.take(80) }
        return ytFail("dialóg sa nezavrel; texty: ${texts.joinToString(" / ").ifEmpty { "(žiadne)" }}", clicked = true)
    }

    // ------------------------------------------------------------------
    // Jedna epizóda
    // ------------------------------------------------------------------

    /**
     * Prehrá naučený postup pre epizódu (účet je už prepnutý). Bez obsluhy: krok, ktorý sa nenájde ani po zopakovaní
     * ťuku, uloží diagnostiku a vráti SKIPPED - [runItem] potom skúsi celý postup znova od spustenia TikToku.
     */
    private fun playUpload(steps: List<Step>, ep: Episode, caption: String): Outcome {
        val name = ep.channel.name
        runLog.clear()
        var previous: Step? = null
        // Texty obrazovky, na ktorej sa robil predošlý krok (nové texty ďalšieho kroku sa porovnávajú s nimi).
        var seen: Set<String> = emptySet()
        val total = steps.size
        for ((i, step) in steps.withIndex()) {
            if (stopped) return Outcome.STOPPED
            val n = i + 1
            showProgress(name, n, total)
            sleepStoppable(gapFor(step))
            if (stopped) return Outcome.STOPPED

            val before = previous?.sig ?: emptyList()

            // Vyskakovacie okno, ktoré bolo pri učení: keď sa neukáže, krok sa ticho preskočí.
            if (isOptional(step)) {
                if (awaitScreen(step, OPTIONAL_TIMEOUT_MS, dismiss = false, before = before, seen = seen)) {
                    seen = seenNow()
                    act(step, ep.channel, caption, optional = true)
                }
                previous = step
                continue
            }

            val timeout = timeoutFor(step, previous)
            // Ťuk predošlého kroku TikTok nemusel zachytiť: keď predošlá obrazovka stále svieti, ťuk sa zopakuje.
            val prev = previous
            val retap: (() -> Unit)? = if (prev != null && canRepeat(prev)) {
                { act(prev, ep.channel, caption) }
            } else {
                null
            }
            val screen = awaitScreenOrAhead(step, steps.getOrNull(i + 1), timeout, true, before, seen, retap)
            seen = seenNow()
            if (screen == Screen.AHEAD) {
                // TikTok je už ďalej (krok sa pri učení zapísal dvakrát) - krok netreba robiť.
                runLog.add("$n ${Macro.describe(step)}: už hotové, preskočené")
                previous = step
                continue
            }
            runLog.add("$n ${Macro.describe(step)}: ${screen.name}")
            var result = if (screen == Screen.OK) StepResult.OK else StepResult.NOT_FOUND

            if (result == StepResult.OK && step.type == StepType.POST && !captionOnScreen(caption)) {
                // Bez popisu (kredit hudby) sa neuverejňuje: vloží sa znova, inak nový pokus od začiatku.
                if (!refillCaption(steps, caption) || !captionOnScreen(caption)) {
                    runLog.add("$n: popis chýba a nedá sa vložiť")
                    Diag.save(service, "Popis sa nenašiel pred Uverejniť", name, step, n, steps, runLog)
                    return if (stopped) Outcome.STOPPED else Outcome.SKIPPED
                }
                runLog.add("$n: popis vložený znova")
            }
            if (result == StepResult.OK) {
                result = act(step, ep.channel, caption)
                if (result != StepResult.OK) runLog.add("$n: ${result.name}")
                // Na Uverejniť sa ťuklo, len to systém nepotvrdil: TikTok mohol ťuk prijať, preto sa už nikdy neopakuje.
                if (step.type == StepType.POST && result == StepResult.FAILED) result = StepResult.OK
            }
            if (result != StepResult.OK) {
                if (stopped) return Outcome.STOPPED
                val what = if (result == StepResult.FAILED) "zlyhal" else "sa nenašiel"
                Diag.save(service, "Krok $n $what", name, step, n, steps, runLog)
                return Outcome.SKIPPED
            }

            if (step.type == StepType.POST) return afterPost(ep, step, n, steps)
            previous = step
        }
        ask("Postup skončil bez kroku Uverejniť.", "Zavrieť" to Decision.STOP)
        return Outcome.STOPPED
    }

    /**
     * Po ťuku na Uverejniť sa kanál už nikdy neopakuje (ani po Stop, ani v ďalšom pokuse či behu): pomalé uverejnenie by
     * inak poslalo video dvakrát. [step] = krok naučeného postupu, null = nahratie cez zdieľanie ([playShare]).
     */
    private fun afterPost(ep: Episode, step: Step?, n: Int, steps: List<Step>): Outcome {
        val name = ep.channel.name
        Store.setDone(service, ep.key, true)
        PhonePosts.addLocalSubmit(service, ep, PhonePosts.TIKTOK)
        var posted = confirmPosted(step?.sel)
        if (!posted && !stopped) {
            // Uverejniť stále svieti: druhý ťuk by pri pomalom nahrávaní poslal video dvakrát (23. 11.),
            // preto sa už len čaká ešte raz tak dlho; nepotvrdené = UNSURE, kanál sa aj tak neopakuje.
            runLog.add("$n: Uverejniť ešte svieti, čakám (bez druhého ťuku)")
            posted = confirmPosted(step?.sel)
        }
        if (stopped) return Outcome.STOPPED
        if (!posted) {
            runLog.add("$n: uverejnenie sa nepotvrdilo")
            Diag.save(service, "Uverejnenie sa nepotvrdilo", name, step, n, steps, runLog)
            return Outcome.UNSURE
        }
        Diag.appendPosted(service, ep)
        overlay.show("✔ $name: uverejnené, čakám…", stopButton())
        sleepStoppable(AFTER_POST_WAIT_MS)
        return Outcome.DONE
    }

    // ------------------------------------------------------------------
    // TikTok cez zdieľanie (bez galérie)
    // ------------------------------------------------------------------

    /**
     * Nahratie bez galérie: TikTok dostane priamo súbor dielu [uri] a otvorí s ním editor, takže sa nedá vybrať iné video
     * (24. 12. 2026 pás „Recap your 2026“ posunul mriežku galérie a ťuk podľa polohy vybral cudzie video). Každý krok čaká
     * na svoj prvok, naslepo sa neťuká; čo sa nenájde, ide do diagnostiky a nič sa neuverejní.
     * [dry] = skúška: všetko okrem ťuku na Uverejniť.
     */
    private fun playShare(ep: Episode, uri: Uri?, caption: String, dry: Boolean = false): Outcome {
        val name = ep.channel.name
        runLog.clear()

        fun step(n: Int, what: String) {
            showProgress(name, n, SHARE_STEPS)
            runLog.add("$n $what")
            plog("tiktok ${ep.id}: $n/$SHARE_STEPS $what")
        }

        fun bail(why: String): Outcome {
            if (stopped) return Outcome.STOPPED
            plog("tiktok ${ep.id}: $why")
            Diag.save(service, why, name, null, 0, log = runLog)
            return Outcome.SKIPPED
        }

        step(1, "otváram video v editore")
        if (uri == null) return bail("Video nie je v galérii")
        if (!TikTokShare.openEditor(service, uri)) return bail("TikTok video neprijal")
        var next = pollNode(EDITOR_WAIT_MS, dismiss = true) { editorNext(it) } ?: return bail("Editor s videom sa neotvoril")
        sleepStoppable(EDITOR_SETTLE_MS)

        step(2, "editor je otvorený, idem na popis")
        var page: AccessibilityNodeInfo? = null
        for (tap in 1..NEXT_TAPS) {
            if (stopped) return Outcome.STOPPED
            click(next)
            page = pollNode(POST_PAGE_WAIT_MS, dismiss = true) { nodes -> if (postButton(nodes) != null) descriptionField(nodes) else null }
            if (page != null) break
            runLog.add("2: Next ($tap×) neotvorilo stránku s popisom")
            next = pollNode(TARGET_WAIT_MS) { editorNext(it) } ?: break
        }
        if (page == null) return bail("Stránka s popisom sa neotvorila")

        step(3, "vkladám popis")
        if (!writeDescription(caption) || !tiktokMentions(caption)) return bail("Popis sa nepodarilo vložiť")

        if (ep.ai) {
            tiktokAiLabel()?.let { return bail("označenie AI sa nepodarilo zapnúť: $it") }
            runLog.add("označenie AI zapnuté")
            plog("tiktok ${ep.id}: označenie AI zapnuté")
        }

        step(4, if (dry) "skúška, na Uverejniť neťukám" else "uverejňujem")
        sleepStoppable(1_000)
        val post = pollNode(TARGET_WAIT_MS) { postButton(it) } ?: return bail("Tlačidlo Uverejniť sa nenašlo")
        // Bez popisu (reklama, kredit hudby) sa neuverejňuje.
        if (!captionOnScreen(caption)) return bail("Popis chýba pred Uverejniť")
        if (stopped) return Outcome.STOPPED
        if (dry) return Outcome.DONE
        click(post)
        return afterPost(ep, null, SHARE_STEPS, emptyList())
    }

    /** Zapne na stránke pred uverejnením „AI-generated content“ (panel More); null = zapnuté a stránka je späť. */
    private fun tiktokAiLabel(): String? {
        fun moreRow(nodes: List<AccessibilityNodeInfo>) = nodes.firstOrNull { n ->
            n.isVisibleToUser && cls(n) == CLS_BUTTON && Nodes.ownDesc(n) == "More" &&
                Nodes.collect(listOf(n)).any { Nodes.ownText(it) == "More" }
        }
        fun aiRow(nodes: List<AccessibilityNodeInfo>) = nodes.firstOrNull { n ->
            n.isVisibleToUser && n.isCheckable && n.isClickable &&
                Nodes.ownDesc(n)?.startsWith("AI-generated content", ignoreCase = true) == true
        }
        fun aiOn(nodes: List<AccessibilityNodeInfo>) = aiRow(nodes)?.takeIf { it.refresh() && it.isChecked }

        var on = false
        for (attempt in 1..2) {
            if (stopped) return "zastavené"
            var row = pollNode(1_500L) { aiRow(it) }
            if (row == null) {
                click(pollNode(TARGET_WAIT_MS) { moreRow(it) } ?: return "riadok More sa nenašiel")
                row = pollNode(TARGET_WAIT_MS) { aiRow(it) } ?: return "riadok AI-generated content sa nenašiel"
            }
            if (row.refresh() && row.isChecked) {
                on = true
                break
            }
            // Ťuk na malý vypínač v riadku: stred riadku je text s odkazom „Learn more“.
            val inner = Nodes.collect(listOf(row)).drop(1).firstOrNull { it.isCheckable }
            click(inner ?: row)
            // Prvýkrát sa TikTok pýta v okne „Labelling AI-generated content“.
            pollNode(3_000L) { Nodes.findByLabels(it, listOf("Turn on")) }?.let { click(it) }
            if (pollNode(TARGET_WAIT_MS) { aiOn(it) } != null) {
                on = true
                break
            }
        }
        if (!on) return "vypínač ostal vypnutý"
        for (i in 1..2) {
            if (pollNode(1_000L) { aiRow(it) } != null) back(1_500)
        }
        val page = pollNode(TARGET_WAIT_MS) { nodes ->
            if (aiRow(nodes) == null && descriptionField(nodes) != null) postButton(nodes) else null
        }
        return if (page != null) null else "po zavretí panela sa stránka s popisom nevrátila"
    }

    /** „Next“ v editore: presný text; stránka s popisom (editovateľné pole) sa neráta. */
    private fun editorNext(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? =
        if (descriptionField(nodes) != null) null else Nodes.findByLabels(nodes, EDITOR_NEXT)

    private fun postButton(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? = Nodes.findByLabels(nodes, Recorder.POST_LABELS)

    /** Pole popisu na stránke pred uverejnením: najväčšie viditeľné editovateľné pole. */
    private fun descriptionField(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? =
        nodes.filter { it.isVisibleToUser && it.isEditable && !Nodes.bounds(it).isEmpty }
            .maxByOrNull { val r = Nodes.bounds(it); r.width() * r.height() }

    /** Ťukne do poľa, vloží [caption] a zavrie klávesnicu. True = popis je v poli a vidieť Uverejniť. */
    private fun writeDescription(caption: String): Boolean {
        // Bez sledovania okien sa nedá zistiť, či klávesnica zakrýva Uverejniť, preto sa vtedy vôbec neukáže.
        if (!Nodes.isTracking(service) && !keyboardHidden) keyboardHidden = setKeyboard(AccessibilityService.SHOW_MODE_HIDDEN)
        for (attempt in 1..CAPTION_ATTEMPTS) {
            click(pollNode(TARGET_WAIT_MS) { descriptionField(it) } ?: return false)
            sleepStoppable(1_000)
            val field = pollNode(TARGET_WAIT_MS) { descriptionField(it) } ?: return false
            val filled = Nodes.fillText(service, field, caption)
            sleepStoppable(800)
            // Klávesnica a ponuka hashtagov zakrývajú Uverejniť. Späť len vtedy, inak by zavrelo celú stránku.
            val ime = Nodes.imeShown(service)
            if (ime || pollNode(1_500L) { postButton(it) } == null) back(1_500)
            if (stopped) return false
            if (captionOnScreen(caption) && pollNode(TARGET_WAIT_MS) { postButton(it) } != null) return true
            runLog.add("3: pokus $attempt nevyšiel (vložené=$filled, klávesnica=$ime)")
        }
        return false
    }

    /**
     * „@ucet“ vložené ako text je na TikToku len text; skutočné označenie spraví až tlačidlo „Mention“ a výber účtu (BOXABL ho žiada).
     * Popis sa vloží bez označení a každé sa vyberie na svojom mieste, od posledného. Keď to nejde, ostane obyčajný text.
     * False = popis sa už nepodarilo vrátiť.
     */
    private fun tiktokMentions(caption: String): Boolean {
        val places = ArrayList<Pair<Int, String>>()                  // miesto v popise bez označení, účet
        val plain = StringBuilder()
        var from = 0
        for (m in MENTION.findAll(caption)) {
            plain.append(caption, from, m.range.first)
            places.add(plain.length to m.value)
            from = m.range.last + 1
        }
        if (places.isEmpty()) return true
        plain.append(caption.substring(from))
        val done = writeDescription(plain.toString()) && places.asReversed().all { (pos, tag) -> tiktokMention(pos, tag) }
        val note = "označenie ${places.joinToString(" ") { it.second }} ${if (done) "vložené" else "sa nepodarilo, ostáva text"}"
        runLog.add(note)
        plog("tiktok: $note")
        return done || (!stopped && writeDescription(caption))
    }

    /** Vloží na miesto [pos] popisu označenie [tag]: „Mention“, hľadanie, riadok s presne týmto účtom (ponuka je plná napodobenín). */
    private fun tiktokMention(pos: Int, tag: String): Boolean {
        fun search(nodes: List<AccessibilityNodeInfo>) = nodes.firstOrNull { n ->
            n.isVisibleToUser && n.isEditable && listOf(n.text, n.hintText).any { it?.startsWith("Search") == true }
        }
        val field = pollNode(TARGET_WAIT_MS) { descriptionField(it) } ?: return false
        val before = field.text?.length ?: return false
        val cursor = android.os.Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, pos)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, pos)
        }
        field.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        if (!field.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, cursor)) return false
        sleepStoppable(500)
        click(pollNode(TARGET_WAIT_MS) { Nodes.findByLabels(it, listOf("Mention")) } ?: return false)
        val box = pollNode(TARGET_WAIT_MS) { search(it) } ?: return false
        // TikTok ukáže správny účet len v niektorom hľadaní, inak samé napodobeniny (27. 12.: asi v jednom z desiatich).
        var row: AccessibilityNodeInfo? = null
        var tries = 0
        while (row == null && tries < MENTION_TRIES && !stopped) {
            if (tries++ > 0) {
                Nodes.fillText(service, box, "")
                sleepStoppable(700)
            }
            Nodes.fillText(service, box, tag.removePrefix("@"))
            sleepStoppable(1_000)
            row = pollNode(3_500L) { nodes ->
                nodes.firstOrNull { it.isVisibleToUser && !it.isEditable && Nodes.ownText(it)?.trim().equals(tag, ignoreCase = true) }
            }
        }
        plog("tiktok: $tag ${if (row != null) "v ponuke na $tries. hľadanie" else "nie je v ponuke ani na $tries. hľadanie"}")
        if (row != null) click(row)
        val ok = row != null && pollNode(TARGET_WAIT_MS) { nodes ->
            if (search(nodes) != null) null else descriptionField(nodes)?.takeIf { (it.text?.length ?: 0) > before && it.text[pos] == '@' }
        } != null
        for (i in 1..3) if (pollNode(500L) { search(it) } != null) back(1_000)
        if (Nodes.imeShown(service)) back(1_500)
        return ok && pollNode(TARGET_WAIT_MS) { postButton(it) } != null
    }

    /**
     * Po ťuku na Uverejniť: potvrdí okno „Post video publicly?“ ([POST_CONFIRM]) a počká, kým tlačidlo Uverejniť zmizne.
     * False = TikTok je po [POSTED_WAIT_MS] stále na obrazovke s Uverejniť (video sa neuverejnilo).
     */
    private fun confirmPosted(sel: Selector?): Boolean {
        val size = Nodes.screenSize(service)
        val start = SystemClock.uptimeMillis()
        var confirms = 0
        while (!stopped && SystemClock.uptimeMillis() - start < POSTED_WAIT_MS) {
            sleepStoppable(POSTED_POLL_MS)
            val nodes = try {
                Nodes.collect(Nodes.tiktokRoots(service))
            } catch (e: Exception) {
                emptyList()
            }
            if (nodes.isEmpty()) continue
            val confirm = Nodes.findByLabels(nodes, POST_CONFIRM)
            if (confirm != null) {
                if (confirms < MAX_CONFIRMS) {
                    runLog.add("potvrdenie „${Nodes.label(confirm)}“")
                    click(confirm)
                    confirms++
                }
                continue
            }
            if ((sel?.let { findLabeled(nodes, it, size.x, size.y) } ?: postButton(nodes)) == null) return true
        }
        return false
    }

    /** Krok po výbere videa (obrazovka galérie) a krok v editore čakajú dlhšie. */
    private fun timeoutFor(step: Step, previous: Step?): Long {
        val afterPick = previous != null && previous.sig.any { s -> PICKER_WORDS.any { it.equals(s, ignoreCase = true) } }
        val editor = step.sig.any { it.equals("Add sound", ignoreCase = true) }
        return if (afterPick || editor) AFTER_PICK_TIMEOUT_MS else SCREEN_TIMEOUT_MS
    }

    /** Ťuk na zatvorenie vyskakovacieho okna (štítok zo [SAFE_DISMISS]) - nemusí sa vždy ukázať. */
    private fun isOptional(step: Step): Boolean {
        if (step.type != StepType.CLICK) return false
        val label = step.sel.text ?: step.sel.desc ?: return false
        return SAFE_DISMISS.any { it.equals(label, ignoreCase = true) }
    }

    /** Krok, ktorý sa smie zopakovať, keď TikTok jeho ťuk nezachytil: obyčajný ťuk (nie popis, Uverejniť ani okno). */
    private fun canRepeat(step: Step): Boolean =
        (step.type == StepType.CLICK || step.type == StepType.LONG) && !isOptional(step)

    /** Popis nie je na obrazovke: vloží ho znova do poľa popisu. False = pole sa nenašlo alebo sa nedalo vyplniť. */
    private fun refillCaption(steps: List<Step>, caption: String): Boolean {
        val sel = steps.firstOrNull { it.type == StepType.CAPTION }?.sel ?: return false
        val size = Nodes.screenSize(service)
        val field = pollNode(TARGET_WAIT_MS) { captionField(it, sel, size.x, size.y) } ?: return false
        if (!Nodes.fillText(service, field, caption)) return false
        sleepStoppable(800)
        return !stopped
    }

    /** Pauza pred krokom: naučené kroky max [MAX_GAP_MS]; krok bez podpisu obrazovky (vstavaný postup) čaká celý gapMs. */
    private fun gapFor(step: Step): Long = if (step.sig.isEmpty()) step.gapMs else minOf(step.gapMs, MAX_GAP_MS)

    private fun showProgress(name: String, n: Int, total: Int) {
        overlay.show("▶ $name: krok $n/$total$note", stopButton())
    }

    private fun stopButton() = OverlayButton("Stop") { stop() }

    // ------------------------------------------------------------------
    // Obrazovka a prvok kroku
    // ------------------------------------------------------------------

    private fun awaitScreen(
        step: Step,
        timeoutMs: Long,
        dismiss: Boolean = true,
        before: List<String> = emptyList(),
        seen: Set<String> = emptySet(),
    ): Boolean = awaitScreenOrAhead(step, null, timeoutMs, dismiss, before, seen) == Screen.OK

    /** Texty, ktoré sú teraz vidieť v TikToku (malými písmenami); pri chybe prázdna množina. */
    private fun seenNow(): Set<String> = try {
        Nodes.visibleTexts(Nodes.collect(Nodes.tiktokRoots(service)))
    } catch (e: Exception) {
        emptySet()
    }

    /**
     * Čaká, kým obrazovka TikToku zodpovedá podpisu kroku: aspoň Nodes.sigNeed textov podpisu je vidieť a aj
     * niektoré texty, ktoré na predošlej obrazovke neboli (jej podpis [before] a všetko, čo na nej bolo vidieť pri
     * prehrávaní, [seen]) - inak by sa ťuklo skôr, než sa obrazovka zmení (kamera, galéria a editor majú spoločné
     * „Add sound“, „Music“, „Next“…). Po [RELAX_MS] stačí aj to, že predošlá obrazovka zmizla.
     *
     * AHEAD = TikTok je už na obrazovke kroku [ahead] (krok sa pri učení zapísal dvakrát alebo sa už vykonal):
     * aspoň 3 s nesedí obrazovka kroku ani predošlá, ale sedí obrazovka ďalšieho kroku aj s jeho novými textami.
     * Kým čaká dlhšie než 4 s, skúša zavrieť vyskakovacie okná ([dismiss]) - nikdy prvkom z obrazovky kroku
     * ani predošlej (krížik „Close“ galérie). TIMEOUT = vypršal čas / Stop.
     */
    private fun awaitScreenOrAhead(
        step: Step,
        ahead: Step?,
        timeoutMs: Long,
        dismiss: Boolean,
        before: List<String>,
        seen: Set<String>,
        retap: (() -> Unit)? = null,
    ): Screen {
        val need = Nodes.sigNeed(step.sig)
        val fresh = Nodes.sigNew(step.sig, before + seen)
        // 1 nový text môže byť náhoda (bublina s radou), 4+ nových = iná obrazovka: musia byť vidieť aspoň 2
        // („Next“ je v galérii aj v editore).
        val freshNeed = when {
            fresh.size < 2 -> 0
            fresh.size < 4 -> 1
            else -> 2
        }
        val beforeNeed = Nodes.sigNeed(before)
        // Texty, ktoré mala len predošlá obrazovka (nie táto) - ťuk sa opakuje, len keď svietia všetky.
        val beforeOnly = Nodes.sigNew(before, step.sig)
        val canAhead = ahead != null && ahead.sig.isNotEmpty() &&
            (step.type == StepType.CLICK || step.type == StepType.LONG || step.type == StepType.SWIPE)
        val aheadFresh = if (ahead != null && canAhead) Nodes.sigNew(ahead.sig, step.sig + seen) else emptyList()
        val keep = step.sig + before
        val start = SystemClock.uptimeMillis()
        var lastDismissAt = 0L
        var lastTapAt = start
        var repeats = 0
        while (!stopped) {
            val elapsed = SystemClock.uptimeMillis() - start
            var busy = false
            val visible = try {
                val nodes = Nodes.collect(Nodes.tiktokRoots(service))
                busy = nodes.any { it.isVisibleToUser && it.className?.toString()?.contains("ProgressBar") == true }
                if (nodes.isEmpty()) null else Nodes.visibleTexts(nodes)
            } catch (e: Exception) {
                null
            }
            if (visible != null) {
                val changed = Nodes.sigOverlap(fresh, visible) >= freshNeed ||
                    (elapsed >= RELAX_MS && (beforeNeed == 0 || Nodes.sigOverlap(before, visible) < beforeNeed))
                if (Nodes.sigOverlap(step.sig, visible) >= need && changed) return Screen.OK
                // Predošlá obrazovka už nesmie byť vidieť (inak sa len pomaly otvára obrazovka tohto kroku).
                if (ahead != null && aheadFresh.size >= 2 && elapsed >= AHEAD_AFTER_MS &&
                    (beforeNeed == 0 || Nodes.sigOverlap(before, visible) < beforeNeed) &&
                    Nodes.sigOverlap(ahead.sig, visible) >= Nodes.sigNeed(ahead.sig) &&
                    Nodes.sigOverlap(aheadFresh, visible) >= 2
                ) {
                    return Screen.AHEAD
                }
                // Ťuk predošlého kroku sa stratil: svietia všetky texty, ktoré mala len predošlá obrazovka, nič nové
                // z tohto kroku a nič sa nenačítava (koliesko, percentá, Loading) -> zopakovať ([retap], najviac
                // [MAX_REPEATS]×).
                if (retap != null && repeats < MAX_REPEATS && SystemClock.uptimeMillis() - lastTapAt >= LOST_TAP_MS &&
                    beforeOnly.isNotEmpty() && Nodes.sigOverlap(beforeOnly, visible) == beforeOnly.size &&
                    Nodes.sigOverlap(fresh, visible) == 0 && !busy &&
                    visible.none { t -> PERCENT.containsMatchIn(t) || BUSY_WORDS.any { t.contains(it) } }
                ) {
                    repeats++
                    runLog.add("opakujem ťuk predošlého kroku ($repeats×)")
                    retap()
                    lastTapAt = SystemClock.uptimeMillis()
                }
            }
            val now = SystemClock.uptimeMillis()
            if (now - start >= timeoutMs) return Screen.TIMEOUT
            // Obrazovka sa dlho neukazuje -> možno ju zakrýva vyskakovacie okno TikToku, skúsime ho bezpečne zavrieť.
            if (dismiss && now - start > DISMISS_AFTER_MS && now - lastDismissAt >= DISMISS_EVERY_MS) {
                lastDismissAt = now
                try {
                    dismissPopup(keep)
                } catch (e: Exception) {
                    // zatváranie okna je len pomoc
                }
            }
            sleepStoppable(POLL_MS)
        }
        return Screen.TIMEOUT
    }

    /** Vykoná krok na obrazovke, ktorá už zodpovedá podpisu. [optional] = bez ťuku podľa polohy. */
    private fun act(step: Step, channel: Channel, caption: String, optional: Boolean = false): StepResult {
        val size = Nodes.screenSize(service)
        val sel = step.sel
        return when (step.type) {
            StepType.BACK ->
                if (service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) StepResult.OK else StepResult.FAILED
            StepType.SWIPE -> {
                val ms = step.durMs.coerceIn(100L, 1_500L)
                if (swipe(sel.relX * size.x, sel.relY * size.y, step.endX * size.x, step.endY * size.y, ms)) {
                    StepResult.OK
                } else {
                    StepResult.FAILED
                }
            }
            StepType.CAPTION -> {
                val field = pollNode(TARGET_WAIT_MS) { captionField(it, sel, size.x, size.y) } ?: return StepResult.NOT_FOUND
                if (Nodes.fillText(service, field, caption)) StepResult.OK else StepResult.FAILED
            }
            StepType.ACCOUNT -> {
                val node = pollNode(TARGET_WAIT_MS) { Nodes.findAccount(it, Accounts.keys(channel)) } ?: return StepResult.NOT_FOUND
                if (click(node)) StepResult.OK else StepResult.FAILED
            }
            StepType.POST -> {
                val node = pollNode(TARGET_WAIT_MS) {
                    findLabeled(it, sel, size.x, size.y) ?: Nodes.findByLabels(it, Recorder.POST_LABELS)
                } ?: return StepResult.NOT_FOUND
                if (click(node)) StepResult.OK else StepResult.FAILED
            }
            StepType.CLICK, StepType.LONG -> {
                val ms = if (step.type == StepType.LONG) Recorder.LONG_MS else Recorder.TAP_MS
                val label = sel.text ?: sel.desc
                if (label != null && isForbidden(label)) return StepResult.NOT_FOUND
                if (usableLabel(sel)) {
                    val node = pollNode(LABEL_WAIT_MS) { findLabeled(it, sel, size.x, size.y) }
                    if (node != null) return if (pressNode(node, ms)) StepResult.OK else StepResult.FAILED
                    // Bez podpisu sa obrazovka nedá overiť: ťuk na zaznamenané miesto by mohol trafiť iné video (24. 12.).
                    if (step.sig.isEmpty()) return StepResult.NOT_FOUND
                }
                if (optional) return StepResult.OK
                // Galéria videí: ťuk až keď sú načítané náhľady (trvanie „0:42“), inak padne do prázdnej mriežky.
                if (step.sig.any { it.equals("Videos", ignoreCase = true) }) {
                    pollNode(GRID_WAIT_MS) { nodes ->
                        nodes.firstOrNull { n -> n.isVisibleToUser && Nodes.ownText(n)?.let { DURATION.matches(it) } == true }
                    }
                    sleepStoppable(400)
                }
                // Záloha: zaznamenané miesto (obrazovka už sedí podľa podpisu).
                val x = sel.relX * size.x
                val y = sel.relY * size.y
                if (sel.relX <= 0f || sel.relY <= 0f || forbiddenAt(x, y)) return StepResult.NOT_FOUND
                if (press(x, y, ms)) StepResult.OK else StepResult.FAILED
            }
        }
    }

    /** Štítok sa dá hľadať: je, nie je zakázaný a nie je to meno niektorého z našich účtov. */
    private fun usableLabel(sel: Selector): Boolean {
        val label = sel.text ?: sel.desc ?: return false
        return !isForbidden(label) && !Accounts.matches(label, allKeys)
    }

    private fun findLabeled(nodes: List<AccessibilityNodeInfo>, sel: Selector, w: Int, h: Int): AccessibilityNodeInfo? {
        if (!usableLabel(sel)) return null
        return Nodes.findExact(nodes, sel, w, h)
    }

    /** Pole popisu: zamerané editovateľné pole, inak editovateľné pole najbližšie k zaznamenanému miestu. */
    private fun captionField(nodes: List<AccessibilityNodeInfo>, sel: Selector, w: Int, h: Int): AccessibilityNodeInfo? {
        val editable = nodes.filter { it.isVisibleToUser && it.isEditable }
        if (editable.isEmpty()) return null
        editable.firstOrNull { it.isFocused }?.let { return it }
        val tx = sel.relX * w
        val ty = sel.relY * h
        return editable.minByOrNull { n ->
            val r = Nodes.bounds(n)
            val dx = r.exactCenterX() - tx
            val dy = r.exactCenterY() - ty
            dx * dx + dy * dy
        }
    }

    private fun isForbidden(label: String): Boolean {
        val l = label.trim()
        return FORBIDDEN.any { it.equals(l, ignoreCase = true) } || l.contains("your story", ignoreCase = true)
    }

    /** Je na mieste [x],[y] prvok „Your Story“ (alebo iný zakázaný)? */
    private fun forbiddenAt(x: Float, y: Float): Boolean {
        val root = Nodes.tiktokRootAt(service, x, y) ?: return false
        val deepest = Nodes.deepestAt(root, x.toInt(), y.toInt()) ?: return false
        val clickable = Nodes.clickableAncestor(deepest)
        val labels = listOfNotNull(
            Nodes.ownText(deepest), Nodes.ownDesc(deepest),
            clickable?.let { Nodes.label(it) }, clickable?.let { Nodes.ownDesc(it) },
        )
        return labels.any { isForbidden(it) }
    }

    /**
     * Zatvorí vyskakovacie okno TikToku: ťukne na viditeľný uzol, ktorého text/popis je presne zo [SAFE_DISMISS]
     * a nie je medzi textami [keep] (obrazovka, ktorá patrí k postupu, napr. krížik „Close“ galérie).
     * Hľadá sa len v oknách TikToku (nikdy v našej karte). True = ťuklo sa.
     */
    private fun dismissPopup(keep: List<String> = emptyList()): Boolean {
        val roots = Nodes.tiktokRoots(service)
        if (roots.isEmpty()) return false
        val labels = SAFE_DISMISS.filter { l -> keep.none { it.equals(l, ignoreCase = true) } }
        if (labels.isEmpty()) return false
        val node = Nodes.findByLabels(Nodes.collect(roots), labels) ?: return false
        return click(node)
    }

    /** Je v niektorom editovateľnom poli TikToku začiatok (25 znakov) popisu? Prázdny popis = vždy true. */
    private fun captionOnScreen(caption: String): Boolean {
        // Po „@“ sa text líši: TikTok ukazuje meno označeného účtu.
        val prefix = caption.trim().take(25).let { it.substringBefore('@').trimEnd().ifEmpty { it } }
        if (prefix.isEmpty()) return true
        return try {
            Nodes.collect(Nodes.tiktokRoots(service)).any { it.isEditable && it.text?.toString()?.contains(prefix) == true }
        } catch (e: Exception) {
            false
        }
    }

    /** Opakovane (každých 300 ms) volá [find], kým nevráti uzol alebo nevyprší čas / Stop. */
    private fun pollNode(
        timeoutMs: Long,
        dismiss: Boolean = false,
        find: (List<AccessibilityNodeInfo>) -> AccessibilityNodeInfo?,
    ): AccessibilityNodeInfo? {
        val start = SystemClock.uptimeMillis()
        var lastDismissAt = 0L
        while (!stopped) {
            val node = try {
                find(Nodes.collect(Nodes.tiktokRoots(service)))
            } catch (e: Exception) {
                null
            }
            if (node != null) return node
            val now = SystemClock.uptimeMillis()
            if (now - start >= timeoutMs) return null
            if (dismiss && now - start > DISMISS_AFTER_MS && now - lastDismissAt >= DISMISS_EVERY_MS) {
                lastDismissAt = now
                try {
                    dismissPopup()
                } catch (e: Exception) {
                }
            }
            sleepStoppable(POLL_MS)
        }
        return null
    }

    // ------------------------------------------------------------------
    // Gestá
    // ------------------------------------------------------------------

    /** Ťuk gestom do stredu uzla (spoľahlivejšie než ACTION_CLICK v TikToku); bez hraníc ACTION_CLICK. */
    private fun click(node: AccessibilityNodeInfo): Boolean = pressNode(node, Recorder.TAP_MS)

    private fun pressNode(node: AccessibilityNodeInfo, ms: Long): Boolean {
        val r = Nodes.bounds(node)
        val size = Nodes.screenSize(service)
        // intersect() pri neprekrytí obdĺžnik nemení -> výsledok sa kontroluje.
        if (r.intersect(0, 0, size.x, size.y) && !r.isEmpty) return press(r.exactCenterX(), r.exactCenterY(), ms)
        val target = Nodes.clickableAncestor(node) ?: return false
        return try {
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (e: Exception) {
            false
        }
    }

    private fun tapRel(relX: Float, relY: Float): Boolean {
        val size = Nodes.screenSize(service)
        return press(relX * size.x, relY * size.y, Recorder.TAP_MS)
    }

    private fun press(x: Float, y: Float, ms: Long): Boolean {
        val size = Nodes.screenSize(service)
        val px = x.coerceIn(0f, (size.x - 1).toFloat())
        val py = y.coerceIn(0f, (size.y - 1).toFloat())
        return gesture(Path().apply { moveTo(px, py) }, ms, px, py)
    }

    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long): Boolean {
        val size = Nodes.screenSize(service)
        val maxX = (size.x - 1).toFloat()
        val maxY = (size.y - 1).toFloat()
        val sx = x1.coerceIn(0f, maxX)
        val sy = y1.coerceIn(0f, maxY)
        val path = Path().apply {
            moveTo(sx, sy)
            lineTo(x2.coerceIn(0f, maxX), y2.coerceIn(0f, maxY))
        }
        return gesture(path, ms, sx, sy)
    }

    /**
     * Pošle gesto do TikToku: najprv všetky naše okná prestanú prijímať dotyky (karta na mieste [x],[y] sa skryje),
     * gesto sa odošle na hlavnom vlákne, počká sa na jeho koniec a okná sa vrátia.
     */
    private fun gesture(path: Path, ms: Long, x: Float, y: Float): Boolean {
        val description = try {
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, ms))
                .build()
        } catch (e: Exception) {
            return false
        }
        overlay.setReplayPassThrough(true, x, y)
        try {
            Thread.sleep(GESTURE_SETTLE_MS)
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
        } catch (e: InterruptedException) {
            return false
        } finally {
            overlay.setReplayPassThrough(false)
        }
    }

    // ------------------------------------------------------------------
    // Čakanie
    // ------------------------------------------------------------------

    /** Ukáže [text] s tlačidlami a čaká na rozhodnutie používateľa (bez časového limitu). Stop vráti STOP. */
    private fun ask(text: String, vararg options: Pair<String, Decision>): Decision {
        decisions.clear()
        val buttons = options.map { (label, d) -> OverlayButton(label) { decisions.offer(d) } }
        overlay.show(text, *buttons.toTypedArray())
        while (!stopped) {
            val d = decisions.poll(200, TimeUnit.MILLISECONDS)
            if (d != null) return d
        }
        return Decision.STOP
    }

    /** Spánok po 100 ms úsekoch, aby Stop zabral hneď. */
    private fun sleepStoppable(ms: Long) {
        var left = ms
        while (left > 0 && !stopped) {
            val slice = minOf(left, 100L)
            try {
                Thread.sleep(slice)
            } catch (e: InterruptedException) {
                return
            }
            left -= slice
        }
    }

    // ------------------------------------------------------------------
    // Nahratie z mobilu: YouTube (Short) a Instagram (Reel); zapína ho kľúč phone_posts vo feede
    // ------------------------------------------------------------------

    private val YT = "com.google.android.youtube"
    private val IG = "com.instagram.android"
    private val CLS_EDITTEXT = "android.widget.EditText"

    private fun plog(msg: String) {
        Log.i(RunAllReceiver.TAG, "phone: $msg")
    }

    /** Nastaví sa tesne pred ťukom na konečné Share (Instagram) / Upload (YouTube); odvtedy sa príspevok už nikdy nesmie skúšať znova. */
    @Volatile
    private var phoneClicked = false

    /** Tesne pred ťukom na konečné Upload/Share: diel sa hneď zapíše ako hotový a jeho odkaz čaká na kampaň, aj keby beh vzápätí spadol. */
    private fun phoneSent(ep: Episode, platform: String) {
        phoneClicked = true
        Store.setPostDone(service, PhonePosts.key(ep, platform))
        PhonePosts.addLocalSubmit(service, ep, platform)
    }

    private fun pfail(reason: String, clicked: Boolean = false): SubmitResult {
        plog("zlyhalo: $reason")
        return SubmitResult(false, reason, false, clicked)
    }

    /** Vlastný text a popis uzla (Compose dáva text raz do text, raz do popisu). */
    private fun labels(n: AccessibilityNodeInfo): List<String> = listOfNotNull(Nodes.ownText(n), Nodes.ownDesc(n))

    /** Všetky uzly okien aplikácie; refresh je len pomoc (keď zlyhá, uzol sa aj tak prejde), aby sa podstrom nestratil. */
    private fun appNodes(pkg: String): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        fun go(n: AccessibilityNodeInfo, depth: Int) {
            if (out.size >= 3_000 || depth > 50) return
            try {
                n.refresh()
            } catch (e: Exception) {
            }
            out.add(n)
            for (i in 0 until n.childCount) {
                val c = try {
                    n.getChild(i)
                } catch (e: Exception) {
                    null
                } ?: continue
                go(c, depth + 1)
            }
        }
        try {
            for (r in Nodes.packageRoots(service, pkg)) go(r, 0)
        } catch (e: Exception) {
        }
        return out
    }

    private fun <T : Any> pollApp(pkg: String, timeoutMs: Long, find: (List<AccessibilityNodeInfo>) -> T?): T? {
        val start = SystemClock.uptimeMillis()
        while (!stopped) {
            val r = try {
                find(appNodes(pkg))
            } catch (e: Exception) {
                null
            }
            if (r != null) return r
            if (SystemClock.uptimeMillis() - start >= timeoutMs) return null
            sleepStoppable(POLL_MS)
        }
        return null
    }

    /** Prvý viditeľný uzol, ktorého text alebo popis obsahuje [s] (bez ohľadu na veľkosť písmen); [editable] = aj editovateľné. */
    private fun has(nodes: List<AccessibilityNodeInfo>, s: String, editable: Boolean = false): AccessibilityNodeInfo? =
        nodes.firstOrNull { n -> (editable || !n.isEditable) && onScreen(n) && labels(n).any { it.contains(s, ignoreCase = true) } }

    /** Prvý viditeľný uzol, ktorého text alebo popis sa presne rovná [s] (bez ohľadu na veľkosť písmen). */
    private fun exact(nodes: List<AccessibilityNodeInfo>, s: String): AccessibilityNodeInfo? =
        nodes.firstOrNull { n -> onScreen(n) && labels(n).any { it.trim().equals(s, ignoreCase = true) } }

    private fun byId(nodes: List<AccessibilityNodeInfo>, suffix: String): AccessibilityNodeInfo? =
        nodes.firstOrNull { it.viewIdResourceName?.endsWith(suffix) == true && onScreen(it) }

    /** Prvých ~40 viditeľných textov/popisov obrazovky do logu (na dolaďovanie selektorov). */
    private fun logScreen(tag: String, pkg: String) {
        val seen = LinkedHashSet<String>()
        val all = appNodes(pkg)
        for (n in all) {
            if (!onScreen(n)) continue
            val id = n.viewIdResourceName?.substringAfterLast('/')?.let { "#$it" } ?: ""
            for (l in labels(n)) {
                seen.add(l.replace(WHITESPACE, " ").take(60) + id)
                if (seen.size >= 40) break
            }
            if (seen.size >= 40) break
        }
        plog("$tag: obrazovka (uzlov ${all.size}; ${Nodes.describeWindows(service)}): ${seen.joinToString(" | ")}")
    }

    /**
     * Ladenie (adb SCREEN_LOG --ez windows true): čo služba vidí teraz, po novom načítaní okien, bez ich sledovania
     * a po jeho zapnutí. False, ak už niečo beží.
     */
    fun logWindows(): Boolean = startThread {
        plog("okná teraz: ${Nodes.describeWindows(service)}")
        Nodes.reloadWindows(service)
        plog("okná po načítaní: ${Nodes.describeWindows(service)}")
        val off = Nodes.trackWindows(service, false)
        sleepStoppable(800)
        plog("okná bez sledovania ($off): ${Nodes.describeWindows(service)}")
        val on = Nodes.trackWindows(service, true)
        sleepStoppable(800)
        plog("okná po zapnutí ($on): ${Nodes.describeWindows(service)}")
    }

    /** Ladenie (adb SCREEN_LOG): strom okien aplikácie [pkg] do logu, bez zásahu do obrazovky. */
    fun logTree(pkg: String) {
        Thread { logTreeNow(pkg) }.start()
    }

    private fun logTreeNow(pkg: String) {
        run {
            val lines = ArrayList<String>()
            fun go(n: AccessibilityNodeInfo, d: Int) {
                if (lines.size >= 200 || d > 40) return
                try {
                    n.refresh()
                } catch (e: Exception) {
                }
                val b = Nodes.bounds(n)
                val plain = Nodes.ownText(n) == null && Nodes.ownDesc(n) == null && n.viewIdResourceName == null && !n.isEditable && !n.isClickable
                if (!plain) lines.add(
                    "${" ".repeat(minOf(d, 12))}${(n.className ?: "?").toString().substringAfterLast('.')} " +
                        "${n.viewIdResourceName?.substringAfterLast('/') ?: ""} t=${Nodes.ownText(n)?.take(40) ?: ""} d=${Nodes.ownDesc(n)?.take(40) ?: ""} " +
                        "[${b.left},${b.top},${b.right},${b.bottom}] c=${n.childCount}${if (n.isEditable) " EDIT" else ""}${if (n.isClickable) " CLK" else ""}",
                )
                for (i in 0 until n.childCount) {
                    val c = try {
                        n.getChild(i)
                    } catch (e: Exception) {
                        null
                    }
                    if (c == null) {
                        lines.add("${" ".repeat(minOf(d + 1, 12))}(child $i = null)")
                        continue
                    }
                    go(c, d + 1)
                }
            }
            try {
                for (r in Nodes.packageRoots(service, pkg)) go(r, 0)
            } catch (e: Exception) {
                lines.add("chyba ${e.javaClass.simpleName}")
            }
            Log.i(RunAllReceiver.TAG, "tree $pkg: ${lines.size} riadkov")
            lines.chunked(12).forEach { Log.i(RunAllReceiver.TAG, "tree: " + it.joinToString(" ¦ ")) }
        }
    }

    private fun setNodeText(node: AccessibilityNodeInfo, text: String): Boolean {
        val b = android.os.Bundle()
        b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        return try {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)
        } catch (e: Exception) {
            false
        }
    }

    private fun back(wait: Long = 1_000) {
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        sleepStoppable(wait)
    }

    private fun goHome() {
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        sleepStoppable(1_500)
    }

    /** Uri videa v galérii: už stiahnuté, inak sa stiahne. */
    private fun phoneVideoUri(ep: Episode): Uri? =
        Downloads.savedUri(service, ep) ?: if (download(ep)) Downloads.savedUri(service, ep) else null

    /** Nahrá diel [item] z mobilu na platformy z [enabled], na ktoré ešte nie je (poradie YouTube, Instagram); jedna zlyhaná platforma nezastaví druhú. */
    private fun runPhonePosts(item: Item, enabled: Set<String>) {
        val ep = item.episode
        for (platform in PhonePosts.pending(service, ep, enabled)) {
            if (stopped) return
            val key = PhonePosts.key(ep, platform)
            Store.addPostTry(service, key)
            phoneClicked = false
            val uri = phoneVideoUri(ep)
            val r = if (uri == null) {
                pfail("video sa nepodarilo stiahnuť")
            } else {
                try {
                    if (platform == PhonePosts.YOUTUBE) postYoutube(ep, uri, false) else postInstagram(ep, uri, false)
                } catch (e: Exception) {
                    pfail("chyba: ${e.javaClass.simpleName}: ${e.message ?: ""}", clicked = phoneClicked)
                }
            }
            // Po ťuku na Share/Upload sa už nikdy neskúša znova, nech dopadlo čokoľvek (aj pri zastavení).
            val sent = r.ok || r.clicked || phoneClicked
            if (stopped && !sent) return
            val reason = if (!r.ok && sent) "odoslané, neoverené (${r.reason})" else r.reason
            Diag.appendPhonePost(service, ep, platform, r.ok, reason, false)
            if (sent) {
                Store.setPostDone(service, key)
                PhonePosts.addLocalSubmit(service, ep, platform)
                PhonePosts.countFree(service, ep, platform)
            }
            overlay.show("$platform: ${ep.channel.name} – ${if (r.ok) "nahrané" else if (sent) "odoslané, neoverené" else "zlyhalo: ${r.reason}"}", stopButton())
            goHome()
        }
    }

    /**
     * Skúška nahratia (adb UPLOAD_TEST): najnovší diel sady, celý postup; pri [dry] sa na Upload/Share neklikne a koncept sa zahodí.
     * TikTok sa skúša vždy len nanečisto. [blind] 1 alebo 2 = skúška so starým zoznamom okien (pozri [Nodes.fakeBlind]).
     */
    fun uploadTest(
        platform: String, set: String, dry: Boolean, url: String? = null, title: String? = null, caption: String? = null, blind: Int = 0,
        ai: Boolean = false,
    ): Boolean = startThread {
        simulated = blind != 0
        Nodes.fakeBlind = blind
        val ch = channels.firstOrNull { it.dropKey == set }
        val found = try {
            if (ch != null && !url.isNullOrBlank()) {
                // Skúška bez dielu vo feede: video zo zadanej adresy.
                val file = Uri.parse(url).lastPathSegment ?: "test.mp4"
                val t = title?.takeIf { it.isNotBlank() } ?: "Test clip"
                Episode(ch, 0, file, t, caption?.takeIf { it.isNotBlank() } ?: t, url, null)
            } else {
                ch?.let { Repo.fetchEpisodes(it, 1).firstOrNull() }
            }
        } catch (e: Exception) {
            null
        }
        val ep = if (ai) found?.copy(ai = true) else found
        val uri = ep?.let { galleryUriByName(it.fileName) ?: phoneVideoUri(it) }
        phoneClicked = false
        if (platform == PhonePosts.TIKTOK) {
            Diag.lastReason = ""
            val ok = ep != null && uri != null && ensureAccount(ep.channel) == Outcome.DONE && openHome() &&
                playShare(ep, uri, ep.text, dry = true) == Outcome.DONE
            val why = if (ok) "OK" else Diag.lastReason.ifEmpty { "diel sady $set sa nenašiel alebo nestiahol" }
            Log.i(RunAllReceiver.TAG, "UPLOAD_TEST: tiktok $set dry=true ok=$ok $why (${ep?.id})")
            overlay.show("Nahratie (skúška, dry): tiktok – $why")
            overlay.hideAfter(8_000)
            if (!stopped) goHome()
            return@startThread
        }
        val r = if (ep == null || uri == null) {
            pfail("diel sady $set sa nenašiel alebo nestiahol")
        } else {
            try {
                if (platform == PhonePosts.YOUTUBE) postYoutube(ep, uri, dry) else postInstagram(ep, uri, dry)
            } catch (e: Exception) {
                pfail("chyba: ${e.javaClass.simpleName}: ${e.message ?: ""}")
            }
        }
        if (ep != null) Diag.appendPhonePost(service, ep, platform, r.ok, r.reason, dry)
        // 25. 11.: an upload test that really published (not dry) must also go to its campaign, like an automatic
        // upload does; on 23. 11. clip-129 (668 views) went out this way and was never submitted.
        if (ep != null && !dry && url.isNullOrBlank() && (r.ok || r.clicked || phoneClicked)) {
            Store.setPostDone(service, PhonePosts.key(ep, platform))
            PhonePosts.addLocalSubmit(service, ep, platform)
            PhonePosts.countFree(service, ep, platform)
        }
        Log.i(RunAllReceiver.TAG, "UPLOAD_TEST: $platform $set dry=$dry ok=${r.ok} ${r.reason}")
        overlay.show("Nahratie (skúška${if (dry) ", dry" else ""}): $platform – ${if (r.ok) "OK" else "zlyhalo"} – ${r.reason}")
        overlay.hideAfter(8_000)
        if (!stopped) goHome()
    }

    /** Skúška: video s týmto názvom, ktoré už je v galérii (ušetrí sťahovanie); inak null. */
    private fun galleryUriByName(name: String): Uri? = try {
        val coll = android.provider.MediaStore.Video.Media.getContentUri(android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
        service.contentResolver.query(
            coll, arrayOf(android.provider.MediaStore.MediaColumns._ID),
            "${android.provider.MediaStore.MediaColumns.DISPLAY_NAME} = ?", arrayOf(name), null,
        )?.use { c -> if (c.moveToFirst()) android.content.ContentUris.withAppendedId(coll, c.getLong(0)) else null }
    } catch (e: Exception) {
        null
    }

    private fun launchApp(pkg: String): Boolean {
        // Mimo nabíjačky obrazovka počas behu zhasne; bez nej appky nevidno (20. 12.: „karta You sa nenašla").
        if (!AutoRun.ensureScreenOn(service)) plog("obrazovka nesvieti alebo je zamknutá")
        if (!startApp(pkg)) return false
        // Keď appku nevidno ani potom, zistí to volajúci (hľadá svoj prvok, zapíše obrazovku a skúsi to znova).
        ensureSeen(if (pkg == YT) "YouTube" else "Instagram", { startApp(pkg) }) { Nodes.packageRoots(service, pkg) }
        return true
    }

    private fun startApp(pkg: String): Boolean {
        val i = service.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        return try {
            service.startActivity(i)
            true
        } catch (e: Exception) {
            false
        }
    }

    private fun normText(n: AccessibilityNodeInfo): String = norm(n.text?.toString() ?: "")

    /** Posunie prvý rolovateľný uzol aplikácie o stranu dopredu. */
    private fun scrollForward(pkg: String) {
        val sc = appNodes(pkg).firstOrNull { it.isScrollable && onScreen(it) } ?: return
        try {
            sc.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        } catch (e: Exception) {
        }
        sleepStoppable(800)
    }

    /** Opak [scrollForward]: o stranu späť. */
    private fun scrollBack(pkg: String) {
        val sc = appNodes(pkg).firstOrNull { it.isScrollable && onScreen(it) } ?: return
        try {
            sc.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        } catch (e: Exception) {
        }
        sleepStoppable(800)
    }

    /** [pollApp] s rolovaním: kým sa [find] nenájde, najviac 3× posunie obrazovku. */
    private fun <T : Any> pollScrolling(pkg: String, find: (List<AccessibilityNodeInfo>) -> T?): T? {
        pollApp(pkg, 3_000L, find)?.let { return it }
        for (i in 1..3) {
            if (stopped) return null
            scrollForward(pkg)
            pollApp(pkg, 1_200L, find)?.let { return it }
        }
        return null
    }

    // ---- YouTube ----

    /** [tag] = pridať #shorts; pri klipoch s #ad nie, kampane chcú #Ad ako prvý hashtag. */
    private fun ytTitle(title: String, tag: Boolean = true): String {
        var t = norm(title)
        if (tag && !t.contains("#shorts", ignoreCase = true) && t.length + 8 <= 100) t += " #shorts"
        t = t.take(100)
        if (t.isNotEmpty() && t.last().isHighSurrogate()) t = t.dropLast(1)
        return t
    }

    /**
     * Prepne kanál v appke YouTube; null = kanál [name] je aktívny, inak zlyhanie.
     * YouTube 21.46 (21. 11. 2026): na karte You je vľavo hore tlačidlo „Accounts“ (predtým „Switch account“) a riadky
     * účtov v okne „Switch accounts“ nemajú pre prístupnosť žiadny text. Preto: riadok podľa mena, ak ho vidno, inak
     * podľa poradia (najviac prvé dva riadky, ostatné účty sa nikdy neťukajú) a vždy overenie podľa mena kanála v hlavičke.
     */
    private fun ytSwitchChannel(name: String): SubmitResult? {
        if (!launchApp(YT)) return pfail("YouTube sa nespustil")
        val size = Nodes.screenSize(service)
        fun findYou(): AccessibilityNodeInfo? = pollApp(YT, 25_000L) { nodes ->
            val m = nodes.filter { n -> onScreen(n) && labels(n).any { it.trim().equals("You", ignoreCase = true) } }
            m.firstOrNull { Nodes.bounds(it).top > size.y * 0.6 } ?: m.firstOrNull()
        }
        var restarted = false
        for (attempt in 1..3) {
            if (stopped) return pfail("zastavené")
            var you = findYou()
            if (you == null && !restarted && !stopped) {
                // 20.–22. 12. sa karta You osemkrát nenašla a neskorší beh vždy prešiel: appka sa raz spustí znova.
                restarted = true
                logScreen("yt", YT)
                plog("yt: karta You sa nenašla, spúšťam YouTube znova")
                goHome()
                if (!launchApp(YT)) return pfail("YouTube sa nespustil")
                you = findYou()
            }
            if (you == null) {
                logScreen("yt", YT)
                return pfail("YouTube: karta You sa nenašla")
            }
            sleepStoppable(1_000)
            tap(you)
            val active = pollApp(YT, 6_000L) { nodes ->
                nodes.firstOrNull { n ->
                    onScreen(n) && Nodes.bounds(n).top < size.y * 0.3 && labels(n).any { it.trim().equals(name, ignoreCase = true) }
                }
            }
            if (active != null) {
                plog("yt: kanál $name je aktívny")
                return null
            }
            if (attempt == 3) break
            val sw = pollApp(YT, 10_000L) { nodes -> exact(nodes, "Accounts") ?: has(nodes, "Switch account") }
            if (sw == null) {
                logScreen("yt", YT)
                return pfail("YouTube: tlačidlo Accounts sa nenašlo")
            }
            tap(sw)
            sleepStoppable(1_500)
            val rows = pollApp(YT, 10_000L) { nodes -> ytAccountRows(nodes).takeIf { it.size >= 2 } }
            if (rows == null) {
                logScreen("yt", YT)
                back()
                return pfail("YouTube: zoznam účtov sa neotvoril")
            }
            val named = rows.firstOrNull { r ->
                subtreeLabels(r).any { l ->
                    l.trim().equals(name, ignoreCase = true) || l.startsWith("$name,", ignoreCase = true) ||
                        l.startsWith("Selected account: $name,", ignoreCase = true)
                }
            }
            val pick = named ?: rows[attempt - 1]
            plog("yt: ťukám účet ${if (named != null) "podľa mena" else "č. $attempt podľa poradia"} (${rows.size} riadkov)")
            tap(pick)
            sleepStoppable(3_000)
        }
        logScreen("yt", YT)
        return pfail("YouTube: kanál $name sa nepodarilo prepnúť")
    }

    /** Riadky okna „Switch accounts“ zhora nadol bez posledného („Manage accounts“). */
    private fun ytAccountRows(nodes: List<AccessibilityNodeInfo>): List<AccessibilityNodeInfo> {
        val list = byId(nodes, "contextual_sheet_elements_recycler_view") ?: return emptyList()
        val lb = Nodes.bounds(list)
        val rows = nodes.filter { n ->
            if (!n.isClickable || !onScreen(n)) return@filter false
            val r = Nodes.bounds(n)
            r.top >= lb.top && r.bottom <= lb.bottom + 2 && r.height() in 90..260 && r.width() > lb.width() / 2
        }.distinctBy { Nodes.bounds(it).top }.sortedBy { Nodes.bounds(it).top }
        return if (rows.size >= 2) rows.dropLast(1) else rows
    }

    /** Texty a popisy uzla a jeho potomkov (do hĺbky 6). */
    private fun subtreeLabels(n: AccessibilityNodeInfo): List<String> {
        val out = ArrayList<String>()
        fun go(x: AccessibilityNodeInfo, d: Int) {
            out.addAll(labels(x))
            if (d >= 6) return
            for (i in 0 until x.childCount) {
                val c = try { x.getChild(i) } catch (e: Exception) { null } ?: continue
                go(c, d + 1)
            }
        }
        go(n, 0)
        return out
    }

    /** Zahodí rozpracované nahrávanie: Navigate up -> dialóg „Discard changes?“ -> Discard. */
    private fun ytDiscard() {
        for (i in 1..4) {
            if (stopped) return
            var d = exact(appNodes(YT), "Discard")
            if (d == null) {
                val up = exact(appNodes(YT), "Navigate up")
                if (up != null) tap(up) else back()
                sleepStoppable(1_200)
                d = pollApp(YT, 3_000L) { exact(it, "Discard") }
            }
            if (d != null) {
                tap(d)
                sleepStoppable(1_500)
                return
            }
            if (has(appNodes(YT), "Add details") == null) return
        }
    }

    private fun isUploadButton(n: AccessibilityNodeInfo): Boolean =
        onScreen(n) && (n.viewIdResourceName?.endsWith("upload_bottom_button") == true ||
            (cls(n) == CLS_BUTTON && labels(n).any { it.trim().equals("Upload", ignoreCase = true) }))

    /** Zvolí „AI use: Yes“ a vráti sa na Add details (aj pri neúspechu, inak by koncept nešiel zahodiť); null = zvolené. */
    private fun ytAiLabel(dry: Boolean): String? {
        val err = ytAiYes(dry)
        for (i in 1..3) {
            if (pollApp(YT, 2_500L) { has(it, "Add details") } != null) break
            val nodes = appNodes(YT)
            val upNode = exact(nodes, "Back") ?: exact(nodes, "Navigate up")
            if (upNode != null) tap(upNode) else back()
        }
        if (pollApp(YT, 8_000L) { has(it, "Add details") } == null) return err ?: "Add details sa nevrátil"
        for (i in 1..3) scrollBack(YT)
        return err
    }

    /** Add details → Attributes → AI use → Yes; null = „Yes“ je overene zvolené. */
    private fun ytAiYes(dry: Boolean): String? {
        fun attributes(nodes: List<AccessibilityNodeInfo>) = exact(nodes, "Attributes") ?: has(nodes, "AI use, Tags")
        var row = pollScrolling(YT) { attributes(it) }
        if (row == null) {
            pollScrolling(YT) { exact(it, "Show more") }?.let {
                tap(it)
                sleepStoppable(1_200)
                row = pollScrolling(YT) { nodes -> attributes(nodes) }
            }
        }
        tap(row ?: return "riadok Attributes sa nenašiel")
        val use = pollApp(YT, 10_000L) { nodes -> if (has(nodes, "Add details") == null) exact(nodes, "AI use") else null }
        if (use == null) {
            logScreen("yt Attributes", YT)
            return "riadok AI use sa nenašiel"
        }
        click(use)
        val yes = pollApp(YT, 10_000L) { nodes -> if (exact(nodes, "No") != null) exact(nodes, "Yes") else null }
        logScreen("yt AI use", YT)
        if (dry) logTreeNow(YT)
        if (yes == null) return "voľba Yes sa nenašla"

        // Zvolené rádio = označený prvok vo výške textu „Yes“.
        fun yesOn(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
            val label = exact(nodes, "Yes") ?: return null
            val y = Nodes.bounds(label).centerY()
            return nodes.firstOrNull { n -> n.isChecked && onScreen(n) && Nodes.bounds(n).let { y >= it.top && y < it.bottom } }
        }
        click(yes)
        if (pollApp(YT, 4_000L) { yesOn(it) } != null) return null
        exact(appNodes(YT), "Yes")?.let { tap(it) }
        return if (pollApp(YT, 4_000L) { yesOn(it) } != null) null else "voľba Yes sa nedá overiť ako zvolená"
    }

    /** Zapíše popis; z „@ucet“ sa stane odkaz len výberom kanála z ponuky, ktorá sa ukáže pri písaní po písmenách. Bez nej ostane text. */
    private fun ytDescription(ed: AccessibilityNodeInfo, caption: String, dry: Boolean): Boolean {
        val m = MENTION.find(caption) ?: return setNodeText(ed, caption)
        fun plain(s: CharSequence?) = (s ?: "").toString().replace('\u00a0', ' ').filter { it.category != CharCategory.FORMAT }
        fun inField(): String {
            ed.refresh()
            return plain(ed.text)
        }
        Nodes.allowTyping(service, true)
        try {
            sleepStoppable(1_500)
            click(ed)
            sleepStoppable(800)
            if (setNodeText(ed, caption.substring(0, m.range.first))) {
                sleepStoppable(700)
                val typed = Nodes.typeText(service, m.value)
                sleepStoppable(500)
                plog("yt: písanie $typed, v poli „${inField().takeLast(14)}“")
                if (!inField().endsWith(m.value)) {
                    for (c in m.value) {
                        Nodes.copyToClipboard(service, c.toString())
                        ed.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                        sleepStoppable(300)
                    }
                    plog("yt: vkladanie po písmenách, v poli „${inField().takeLast(14)}“")
                }
                val row = pollApp(YT, 8_000L) { nodes ->
                    nodes.firstOrNull { n -> !n.isEditable && onScreen(n) && labels(n).any { l -> plain(l).split(WHITESPACE).any { it.equals(m.value, ignoreCase = true) } } }
                }
                if (dry) logTreeNow(YT)
                plog("yt: ponuka pre ${m.value}: ${row?.let { labels(it).firstOrNull() } ?: "nič"}")
                if (row != null) {
                    click(row)
                    sleepStoppable(1_200)
                    Nodes.copyToClipboard(service, caption.substring(m.range.last + 1))
                    ed.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                    sleepStoppable(800)
                    val all = norm(inField())
                    val ok = all.equals(norm(caption), ignoreCase = true)
                    plog("yt: označenie ${m.value} ${if (ok) "vložené" else "sa nepodarilo, ostáva text; bolo: $all"}")
                    if (ok) return true
                }
            }
        } finally {
            Nodes.allowTyping(service, false)
        }
        return setNodeText(ed, caption)
    }

    private fun postYoutube(ep: Episode, uri: Uri, dry: Boolean): SubmitResult {
        val t = PhonePosts.target(ep) ?: return pfail("sada nemá cieľ")
        val name = t.ytName
        val title = ytTitle(ep.titleFor(PhonePosts.YOUTUBE), tag = !ep.needsDisclosure(PhonePosts.YOUTUBE))
        val caption = ep.captionFor(PhonePosts.YOUTUBE)
        overlay.show("YouTube: ${ep.channel.name} – prepínam kanál…", stopButton())
        ytSwitchChannel(name)?.let { return it }
        if (stopped) return pfail("zastavené")

        overlay.show("YouTube: ${ep.channel.name} – otváram nahrávanie…", stopButton())
        val up = Intent("com.google.android.youtube.intent.action.UPLOAD")
            .setDataAndType(uri, "video/mp4")
            .setComponent(android.content.ComponentName(YT, "com.google.android.apps.youtube.app.application.Shell_UploadActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        up.clipData = android.content.ClipData.newRawUri("video", uri)
        try {
            service.startActivity(up)
        } catch (e: Exception) {
            return pfail("nahrávanie YouTube sa nespustilo: ${e.javaClass.simpleName}")
        }
        if (pollApp(YT, 30_000L) { has(it, "Add details") } == null) {
            logScreen("yt", YT)
            if (!stopped) ytDiscard()
            return pfail("obrazovka Add details sa neukázala")
        }
        sleepStoppable(1_500)
        logScreen("yt Add details", YT)

        fun bail(reason: String): SubmitResult {
            logScreen("yt", YT)
            ytDiscard()
            return pfail(reason)
        }

        // Kanál: viditeľný názov očakávaného kanála (pred zadaním textov, aby ho nenahradil text z titulku/popisu).
        if (pollApp(YT, 8_000L) { has(it, name) } == null) return bail("na Add details nie je kanál $name")

        // Title
        overlay.show("YouTube: ${ep.channel.name} – názov…", stopButton())
        val titleNode = pollApp(YT, 8_000L) { nodes ->
            val ed = nodes.filter { it.isEditable && onScreen(it) }
            ed.firstOrNull { it.hintText?.toString()?.startsWith("Create a title", ignoreCase = true) == true }
                ?: ed.firstOrNull { cls(it) == CLS_EDITTEXT }
        } ?: return bail("pole Title sa nenašlo")
        setNodeText(titleNode, title)
        sleepStoppable(700)
        val titlePrefix = norm(title).take(30)
        fun titleOk(nodes: List<AccessibilityNodeInfo>) = nodes.any { it.isEditable && normText(it).startsWith(titlePrefix) }
        if (!titleOk(appNodes(YT))) return bail("názov sa nezapísal")

        // Audience (povinné)
        var audience = has(appNodes(YT), "not Made for Kids") != null
        if (!audience) {
            val row = pollScrolling(YT) { has(it, "Select audience") }
                ?: return bail("riadok Audience sa nenašiel")
            tap(row)
            // Okno Audience sa niekedy otvorí neskoro alebo ťuk nezaberie (Spyro klipy 17.–20. 12.): ťukni ešte raz a počkaj dlhšie.
            var no = pollApp(YT, 12_000L) { has(it, "not Made for Kids") }
            if (no == null) {
                logScreen("yt Audience 1", YT)
                has(appNodes(YT), "Select audience")?.let { tap(it) }
                no = pollApp(YT, 25_000L) { has(it, "not Made for Kids") }
            }
            if (no == null) {
                logScreen("yt Audience 2", YT)
                return bail("voľba Not Made for Kids sa nenašla")
            }
            tap(no)
            sleepStoppable(800)
            val upNode = pollApp(YT, 3_000L) { exact(it, "Navigate up") }
            if (upNode != null) tap(upNode) else back()
            if (pollApp(YT, 8_000L) { has(it, "Add details") } == null) return bail("po Audience sa Add details nevrátil")
            audience = true
        }

        // Description (povinné len pri klipe s označením reklamy #ad)
        var described = false
        var dRow = pollScrolling(YT) { has(it, "Add description", editable = true) }
        if (dRow == null) {
            // Popis býva až pod „Show more“.
            val more = pollScrolling(YT) { exact(it, "Show more") }
            if (more != null) {
                tap(more)
                sleepStoppable(1_200)
                logScreen("yt po Show more", YT)
                if (dry) logTreeNow(YT)
                dRow = pollScrolling(YT) { nodes ->
                    has(nodes, "Add description", editable = true)
                        ?: nodes.firstOrNull { n -> onScreen(n) && labels(n).any { it.contains("description", ignoreCase = true) } && !normText(n).startsWith(titlePrefix) }
                }
            }
        }
        if (dRow == null) {
            plog("yt: riadok Add description sa nenašiel, pokračujem bez popisu")
        } else {
            overlay.show("YouTube: ${ep.channel.name} – popis…", stopButton())
            val inline = dRow.isEditable
            if (!inline) tap(dRow)
            val ed = if (inline) dRow else pollApp(YT, 8_000L) { nodes ->
                val c = nodes.filter { it.isEditable && onScreen(it) && !normText(it).startsWith(titlePrefix) }
                c.firstOrNull { it.hintText?.toString()?.contains("description", ignoreCase = true) == true } ?: c.firstOrNull()
            }
            if (ed == null) {
                plog("yt: pole popisu sa nenašlo, pokračujem bez popisu")
            } else {
                val ok = ytDescription(ed, caption, dry)
                sleepStoppable(500)
                described = ok
                plog("yt: popis ${if (ok) "zapísaný" else "sa nezapísal"}")
                if (!inline) for (i in 1..3) {
                    val upNode = exact(appNodes(YT), "Navigate up")
                    if (upNode != null) tap(upNode) else back()
                    sleepStoppable(1_000)
                    if (appNodes(YT).none { it.isEditable && onScreen(it) && !normText(it).startsWith(titlePrefix) }) break
                }
            }
            if (pollApp(YT, 8_000L) { has(it, "Add details") } == null) return bail("po popise sa Add details nevrátil")
        }

        if (!described && ep.needsDisclosure(PhonePosts.YOUTUBE)) return bail("popis s #ad sa nezapísal, bez neho sa klip nezverejní")

        // Visibility: od 3. 12. YouTube na niektorých kanáloch predvolí Private ("Videos are now private by default").
        // Prepneme na Public pre toto jedno video; tvrdá kontrola nižšie ostáva a pri neúspechu sa nič neodošle.
        val visRow = appNodes(YT).let { nodes -> exact(nodes, "Private") ?: exact(nodes, "Unlisted") }
        if (visRow != null) {
            plog("yt: viditeľnosť je ${labels(visRow).firstOrNull()}, prepínam na Public")
            tap(visRow)
            val pub = pollApp(YT, 10_000L) { nodes -> if (has(nodes, "Add details") == null) exact(nodes, "Public") else null }
            logScreen("yt Visibility", YT)
            if (dry) logTreeNow(YT)
            if (pub == null) return bail("voľba Public sa nenašla")
            click(pub)   // ACTION_CLICK na popise tu nič neurobí, treba ťuknutie na súradnice
            // YouTube sa pri Public pýta "Remember that anyone can see public videos" – Got it (Damián povolil 3. 12.).
            val gotIt = pollApp(YT, 4_000L) { exact(it, "Got it") }
            if (gotIt != null) {
                plog("yt: potvrdzujem Got it pri Public")
                if (!tap(gotIt)) click(gotIt)
                sleepStoppable(1_200)
                val still = exact(appNodes(YT), "Got it")
                if (still != null) click(still)
            }
            sleepStoppable(800)
            for (i in 1..3) {
                if (pollApp(YT, 2_500L) { has(it, "Add details") } != null) break
                val nodes = appNodes(YT)
                val upNode = exact(nodes, "Back") ?: exact(nodes, "Navigate up")
                if (upNode != null) tap(upNode) else back()
            }
            if (pollApp(YT, 8_000L) { has(it, "Add details") } == null) return bail("po Visibility sa Add details nevrátil")
        }

        // Až po Visibility: riadok Attributes je dole a obrazovka sa potom vracia navrch pre kontrolu.
        if (ep.ai) {
            overlay.show("YouTube: ${ep.channel.name} – označenie AI…", stopButton())
            ytAiLabel(dry)?.let { return bail("označenie AI sa nepodarilo zapnúť: $it") }
            plog("yt: označenie AI zapnuté")
        }

        // Tvrdá kontrola pred odoslaním
        sleepStoppable(500)
        var fin = appNodes(YT)
        logScreen("yt pred odoslaním", YT)
        if (dry) logTreeNow(YT)
        if (!titleOk(fin)) return bail("kontrola: názov nesedí")
        if (!audience || has(fin, "Select audience") != null) return bail("kontrola: Audience nie je nastavené")
        val badVis = fin.firstOrNull { n ->
            onScreen(n) && !n.isEditable && labels(n).any { l ->
                val x = l.trim().lowercase(Locale.ROOT)
                x == "private" || x == "unlisted" || (x.startsWith("visibility") && (x.contains("private") || x.contains("unlisted")))
            }
        }
        if (badVis != null) return bail("kontrola: viditeľnosť nie je Public (${labels(badVis).firstOrNull()})")
        plog("yt: Public ${if (has(fin, "Public") != null) "viditeľné" else "nepotvrdené (len nie je Private/Unlisted)"}")
        var upload = fin.firstOrNull { isUploadButton(it) }
        if (upload == null) {
            scrollForward(YT)
            fin = appNodes(YT)
            upload = fin.firstOrNull { isUploadButton(it) }
        }
        if (upload == null) return bail("kontrola: tlačidlo Upload sa nenašlo")
        if (!upload.isEnabled) return bail("kontrola: tlačidlo Upload je neaktívne")

        if (dry) {
            plog("yt: dry – kontroly prešli")
            ytDiscard()
            return SubmitResult(true, "dry – kontroly prešli (kanál $name, názov, audience, Public)")
        }

        overlay.show("YouTube: ${ep.channel.name} – nahrávam…", stopButton())
        phoneSent(ep, PhonePosts.YOUTUBE)
        tap(upload)
        val start = SystemClock.uptimeMillis()
        var shot = false
        while (!stopped && SystemClock.uptimeMillis() - start < 90_000L) {
            sleepStoppable(1_000)
            val now = appNodes(YT)
            if (now.isNotEmpty() && has(now, "Add details") == null) {
                plog("yt: Add details zmizlo, počkám 20 s")
                sleepStoppable(20_000)
                return SubmitResult(true, "nahrané")
            }
            if (!shot && SystemClock.uptimeMillis() - start > 12_000L) { shot = true; logScreen("yt po Upload", YT) }
        }
        logScreen("yt po Upload 90 s", YT)
        return pfail(if (stopped) "zastavené po kliknutí na Upload (výsledok neznámy)" else "Add details nezmizlo do 90 s po Upload", clicked = true)
    }

    // ---- Instagram ----

    /** Zahodí rozpracovaný reel: Back -> „Save draft?“ -> Start Again; výber z galérie sa len zruší, nič sa nevyberá. */
    private fun igDiscard() {
        for (i in 1..7) {
            if (stopped) return
            val nodes = appNodes(IG)
            val sa = has(nodes, "Start Again")
            if (sa != null) {
                tap(sa)
                sleepStoppable(1_500)
                pollApp(IG, 3_000L) { byId(it, "gallery_cancel_button") }?.let {
                    tap(it)
                    sleepStoppable(1_000)
                }
                return
            }
            val gc = byId(nodes, "gallery_cancel_button")
            if (gc != null) {
                tap(gc)
                sleepStoppable(1_000)
                return
            }
            if (has(nodes, "New reel") == null && has(nodes, "Save draft") == null && byId(nodes, "clips_right_action_button") == null && byId(nodes, "/share_button") == null) return
            back(1_200)
        }
    }

    /** Spustí Instagram, prepne na účet [user] a otvorí jeho profil; null = hotovo, inak zlyhanie. */
    private fun igSwitch(user: String, name: String): SubmitResult? {
        overlay.show("Instagram: $name – kontrolujem účet…", stopButton())
        if (!launchApp(IG)) return pfail("Instagram sa nespustil")
        // Okno „Rate Instagram" prekryje celú appku: odmietne sa (No, Thanks), nič sa nehodnotí.
        pollApp(IG, 6_000L) { byId(it, "appirater_cancel_button") ?: byId(it, "profile_tab") }?.let { n ->
            if (n.viewIdResourceName?.endsWith("appirater_cancel_button") == true) {
                plog("ig: zatváram okno Rate Instagram (No, Thanks)")
                tap(n)
                sleepStoppable(1_500)
            }
        }
        val tab = pollApp(IG, 30_000L) { byId(it, "profile_tab") }
        if (tab == null) {
            logScreen("ig", IG)
            return pfail("Instagram: profile_tab sa nenašiel (neprihlásený alebo iná obrazovka)")
        }
        sleepStoppable(1_500)
        val longOk = try {
            tab.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
        } catch (e: Exception) {
            false
        }
        if (!longOk) pressNode(tab, 900)
        val row = pollApp(IG, 8_000L) { nodes ->
            nodes.firstOrNull { n -> onScreen(n) && labels(n).any { it.trim().removePrefix("@").equals(user, ignoreCase = true) } }
        }
        if (row == null) {
            logScreen("ig účty", IG)
            back()
            return pfail("Instagram účet $user nie je v mobile prihlásený")
        }
        var sheetGone = false
        for (attempt in 1..3) {
            val r2 = appNodes(IG).firstOrNull { n -> onScreen(n) && labels(n).any { it.trim().removePrefix("@").equals(user, ignoreCase = true) } } ?: row
            when (attempt) {
                1 -> click(r2)
                2 -> (Nodes.clickableAncestor(r2) ?: r2).let { tap(it) }
                else -> click(r2)
            }
            sleepStoppable(3_500)
            logScreen("ig po ťuku na účet ($attempt)", IG)
            if (has(appNodes(IG), "Add Instagram") == null) {
                sheetGone = true
                break
            }
        }
        if (!sheetGone) {
            // Ťuk na už aktívny účet list nezatvorí: zavrie sa tlačidlom Späť, aktívny účet sa overí nižšie.
            back(1_500)
            if (has(appNodes(IG), "Add Instagram") != null) return pfail("Instagram: zoznam účtov sa nezatvoril po výbere $user")
        }
        val size = Nodes.screenSize(service)
        pollApp(IG, 10_000L) { byId(it, "profile_tab") }?.let { click(it) }
        sleepStoppable(2_000)
        logScreen("ig profil", IG)
        val active = pollApp(IG, 10_000L) { nodes ->
            nodes.firstOrNull { n ->
                onScreen(n) && Nodes.bounds(n).top < size.y * 0.2 && labels(n).any { it.trim().removePrefix("@").equals(user, ignoreCase = true) }
            }
        }
        if (active == null) {
            logScreen("ig", IG)
            return pfail("Instagram: po prepnutí nie je aktívny účet $user")
        }
        return null
    }

    /**
     * Na účte [user] otvorí najnovší reel, overí autora a začiatok popisu a cez Share → Copy link dá odkaz do schránky.
     * null = odkaz je v schránke, inak dôvod zlyhania. Nič neuverejňuje ani nemení.
     */
    private fun igCopyReelLink(user: String, caption: String): String? {
        igSwitch(user, user)?.let { return it.reason }
        overlay.show("Instagram: $user – hľadám odkaz na reel…", stopButton())
        val reels = pollApp(IG, 8_000L) { nodes ->
            nodes.firstOrNull { n ->
                onScreen(n) && n.viewIdResourceName?.endsWith("profile_tab_icon_view") == true && labels(n).any { it.trim().equals("Reels", ignoreCase = true) }
            }
        }
        if (reels == null) {
            logScreen("ig reels", IG)
            return "Instagram: karta Reels sa nenašla"
        }
        tap(reels)
        sleepStoppable(3_000)
        val first = pollApp(IG, 10_000L) { nodes ->
            nodes.filter { it.viewIdResourceName?.endsWith("preview_clip_thumbnail") == true && onScreen(it) }
                .minWithOrNull(compareBy({ Nodes.bounds(it).top }, { Nodes.bounds(it).left }))
        }
        if (first == null) {
            logScreen("ig reels", IG)
            return "Instagram: v karte Reels nie je žiadny reel"
        }
        tap(first)
        val share = pollApp(IG, 12_000L) { byId(it, "direct_share_button") }
        if (share == null) {
            logScreen("ig reel", IG)
            back()
            return "Instagram: reel sa neotvoril"
        }
        sleepStoppable(1_000)
        val wanted = norm(caption)
        val viewer = appNodes(IG)
        val authorOk = byId(viewer, "clips_author_username")?.let { n -> labels(n).any { it.trim().equals(user, ignoreCase = true) } } == true
        val captionOk = viewer.any { n ->
            onScreen(n) && labels(n).any { l ->
                val shown = norm(l).trimEnd('…', '.', ' ')
                shown.length >= 10 && (wanted.startsWith(shown) || shown.startsWith(wanted.take(40)))
            }
        }
        if (!authorOk || !captionOk) {
            logScreen("ig reel", IG)
            back()
            return "Instagram: najnovší reel nie je ten náš (autor=$authorOk, popis=$captionOk)"
        }
        val share2 = byId(appNodes(IG), "direct_share_button") ?: share
        tap(share2)
        val story = pollApp(IG, 8_000L) { has(it, "Add to story") }
        if (story == null) {
            logScreen("ig share", IG)
            back()
            back()
            return "Instagram: okno zdieľania sa neotvorilo"
        }
        val size = Nodes.screenSize(service)
        val y = Nodes.bounds(story).exactCenterY()
        fun copyNode(): AccessibilityNodeInfo? {
            val hits = appNodes(IG).filter { n ->
                val r = Nodes.bounds(n)
                onScreen(n) && r.left >= 0 && r.right <= size.x && labels(n).any { it.trim().equals("Copy link", ignoreCase = true) }
            }
            return hits.firstOrNull { it.isClickable } ?: hits.firstOrNull()
        }
        var copy = copyNode()
        for (i in 1..3) {
            if (copy != null || stopped) break
            swipe(size.x * 0.88f, y, size.x * 0.14f, y, 400)
            sleepStoppable(1_200)
            copy = copyNode()
        }
        if (copy == null) {
            logScreen("ig share", IG)
            back()
            back()
            return "Instagram: Copy link sa nenašlo"
        }
        if (!copy.isClickable) click(copy) else tap(copy)
        sleepStoppable(2_000)
        return null
    }

    /** Zapne na „New reel“ vypínač „Add AI label“; [barTop] = horný okraj lišty so Share/Next. null = zapnuté. */
    private fun igAiLabel(barTop: Int): String? {
        fun text(nodes: List<AccessibilityNodeInfo>) =
            nodes.firstOrNull { onScreen(it) && Nodes.ownText(it).equals("Add AI label", ignoreCase = true) }
        // Len vypínač vo výške textu „Add AI label“: pod ním sú rovnaké pre Facebook a Your story.
        fun toggle(nodes: List<AccessibilityNodeInfo>): AccessibilityNodeInfo? {
            val y = Nodes.bounds(text(nodes) ?: return null).centerY()
            return nodes.firstOrNull { n -> n.isCheckable && onScreen(n) && Nodes.bounds(n).let { y >= it.top && y < it.bottom } }
        }
        val sw = pollScrolling(IG) { toggle(it) } ?: return "riadok Add AI label sa nenašiel"
        if (!sw.isChecked) {
            tap(sw)
            fun confirm(): Boolean {
                val nodes = appNodes(IG)
                if (exact(nodes, "Cancel") != null || exact(nodes, "Not now") != null) return false
                val ok = listOf("OK", "Got it", "Turn on", "Continue").firstNotNullOfOrNull { exact(nodes, it) } ?: return false
                plog("ig: potvrdzujem okno k označeniu AI (${labels(ok).firstOrNull()})")
                tap(ok)
                sleepStoppable(1_000)
                return true
            }
            sleepStoppable(1_500)
            val confirmed = confirm()
            // ACTION_CLICK nemusel zabrať: gesto, len ak vypínač neprekrýva lišta so Share.
            if (!confirmed && pollApp(IG, 2_000L) { nodes -> toggle(nodes)?.takeIf { it.isChecked } } == null) {
                val again = toggle(appNodes(IG))
                if (again != null && !again.isChecked && Nodes.bounds(again).bottom <= barTop) {
                    click(again)
                    sleepStoppable(1_500)
                    confirm()
                }
            }
        }
        if (pollApp(IG, 5_000L) { nodes -> toggle(nodes)?.takeIf { it.isChecked } } == null) {
            logTreeNow(IG)
            return "vypínač ostal vypnutý alebo sa objavilo neznáme okno"
        }
        for (i in 1..3) scrollBack(IG)
        return null
    }

    /** Instagram: odkaz na reel sa skopíruje v appke a vloží do poľa kampane (Content Rewards reely v dialógu neukazuje). */
    private fun submitInstagram(s: Submit, dry: Boolean = false): SubmitResult {
        val user = s.account.removePrefix("@")
        clickedSubmit = false
        pastedLink = ""
        val r = if (!s.campaignUrl.startsWith(CAMPAIGN_PREFIX)) fail("adresa kampane nie je povolená") else try {
            Nodes.copyToClipboard(service, "")
            val err = igCopyReelLink(user, s.caption)
            if (err != null) fail(err) else submitLinkOnce(s.id, s.campaignUrl, null, dry)
        } catch (e: Exception) {
            fail("chyba: ${e.javaClass.simpleName}: ${e.message ?: ""}", clicked = clickedSubmit)
        }
        clog("${s.id}: instagram $pastedLink výsledok ok=${r.ok} ${r.reason}")
        Diag.appendSubmitted(service, s.id, user, s.campaignUrl, r.ok, r.reason, dry, s.id, "instagram", pastedLink)
        return r
    }

    private fun postInstagram(ep: Episode, uri: Uri, dry: Boolean): SubmitResult {
        val t = PhonePosts.target(ep) ?: return pfail("sada nemá cieľ")
        val user = t.igUser
        val caption = ep.captionFor(PhonePosts.INSTAGRAM)
        igSwitch(user, ep.channel.name)?.let { return it }
        val size = Nodes.screenSize(service)

        overlay.show("Instagram: ${ep.channel.name} – otváram editor…", stopButton())
        val send = Intent(Intent.ACTION_SEND)
            .setType("video/mp4")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .setComponent(android.content.ComponentName(IG, "com.instagram.share.handleractivity.ReelShareHandlerActivity"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = android.content.ClipData.newRawUri("video", uri)
        try {
            service.startActivity(send)
        } catch (e: Exception) {
            return pfail("Instagram editor sa nespustil: ${e.javaClass.simpleName}")
        }

        fun bail(reason: String): SubmitResult {
            logScreen("ig", IG)
            igDiscard()
            return pfail(reason)
        }

        val next = pollApp(IG, 30_000L) { byId(it, "clips_right_action_button") } ?: return bail("editor reelu sa neukázal")
        sleepStoppable(1_000)
        var reel = false
        for (attempt in 1..3) {
            // Instagram prijme ACTION_CLICK bez účinku, preto gesto; po neúspechu znova s čerstvým uzlom.
            val nx = byId(appNodes(IG), "clips_right_action_button") ?: next
            if (attempt == 2) tap(nx) else click(nx)
            if (pollApp(IG, 8_000L) { has(it, "New reel") } != null) {
                reel = true
                break
            }
        }
        if (!reel) return bail("obrazovka New reel sa neukázala")
        sleepStoppable(1_500)
        logScreen("ig New reel", IG)
        if (dry) logTreeNow(IG)

        // Popis: editovateľný uzol; inak ťuk na pole a nový pokus.
        overlay.show("Instagram: ${ep.channel.name} – popis…", stopButton())
        val capPrefix = norm(caption).take(25)
        fun capOk(nodes: List<AccessibilityNodeInfo>) = nodes.any { n -> n.text?.let { norm(it.toString()).startsWith(capPrefix) } == true }
        fun editable(nodes: List<AccessibilityNodeInfo>) = nodes.firstOrNull { n -> onScreen(n) && (n.isEditable || cls(n) == CLS_EDITTEXT) }
        var written = false
        val ed0 = editable(appNodes(IG))
        if (ed0 != null) {
            written = setNodeText(ed0, caption)
            sleepStoppable(600)
        }
        if (!written || !capOk(appNodes(IG))) {
            val field = has(appNodes(IG), "Write a caption", editable = true)
            if (field != null) {
                tap(field)
                sleepStoppable(1_000)
            }
            val ed = pollApp(IG, 4_000L) { editable(it) }
            if (ed != null) {
                setNodeText(ed, caption)
                sleepStoppable(600)
            }
        }
        if (!capOk(appNodes(IG))) return bail("popis sa nepodarilo zapísať")

        // Hárok „Others can now download…“: jediné okno, ktoré sa smie odkliknúť (OK).
        fun dlSheet(): Boolean {
            val nodes = appNodes(IG)
            if (has(nodes, "Others can now download") == null) return false
            val ok = exact(nodes, "OK") ?: return false
            plog("ig: hárok „Others can now download“ – ťukám OK")
            tap(ok)
            sleepStoppable(1_000)
            return true
        }
        fun isLbl(n: AccessibilityNodeInfo, l: String) = labels(n).any { it.trim().equals(l, ignoreCase = true) }
        // Konečné Share má id presne „share_button“; „direct_share_button“ (poslať priateľovi) je pri každom reeli vo feede.
        fun shareBtn(nodes: List<AccessibilityNodeInfo>) =
            nodes.firstOrNull { n ->
                onScreen(n) && !n.isEditable && isLbl(n, "Share") && n.viewIdResourceName?.endsWith("/direct_share_button") != true &&
                    (n.viewIdResourceName?.endsWith("share_button") == true || cls(n) == CLS_BUTTON)
            }

        // Tvrdá kontrola pred ďalším krokom
        dlSheet()
        var share = byId(appNodes(IG), "/share_button")
        if (share == null) {
            back()
            share = pollApp(IG, 4_000L) { byId(it, "/share_button") }
        }
        if (share == null) return bail("kontrola: tlačidlo Share/Next sa nenašlo")
        if (!capOk(appNodes(IG))) return bail("kontrola: popis nesedí")
        if (!share.isEnabled) return bail("kontrola: tlačidlo Share/Next je neaktívne")

        if (ep.ai) {
            overlay.show("Instagram: ${ep.channel.name} – označenie AI…", stopButton())
            igAiLabel(Nodes.bounds(share).top)?.let { return bail("označenie AI sa nepodarilo zapnúť: $it") }
            plog("ig: označenie AI zapnuté")
            share = pollApp(IG, 4_000L) { byId(it, "/share_button") } ?: return bail("kontrola: po označení AI chýba tlačidlo Share/Next")
            if (!capOk(appNodes(IG))) return bail("kontrola: po označení AI popis nesedí")
        }

        if (isLbl(share, "Next")) {
            // Na „New reel“ je len Next: skutočné Share je až na ďalšej obrazovke (popis je už overený).
            plog("ig: tlačidlo na New reel je Next, idem ďalej")
            overlay.show("Instagram: ${ep.channel.name} – ďalšia obrazovka…", stopButton())
            tap(share)
            sleepStoppable(2_000)
            var fin: AccessibilityNodeInfo? = null
            val t0 = SystemClock.uptimeMillis()
            while (!stopped && SystemClock.uptimeMillis() - t0 < 15_000L) {
                if (dlSheet()) continue
                fin = shareBtn(appNodes(IG))
                if (fin != null) break
                sleepStoppable(700)
            }
            logScreen("ig po Next", IG)
            if (dry) logTreeNow(IG)
            if (fin == null) return bail("po Next sa neukázala obrazovka s tlačidlom Share")
            if (!capOk(appNodes(IG))) plog("ig: popis na poslednej obrazovke sa nedá overiť (overený pred Next)")
            share = fin
        }
        if (!isLbl(share, "Share")) return bail("kontrola: tlačidlo nie je konečné Share (${labels(share).firstOrNull()})")
        if (!share.isEnabled) return bail("kontrola: tlačidlo Share je neaktívne")

        if (dry) {
            plog("ig: dry – kontroly prešli")
            igDiscard()
            return SubmitResult(true, "dry – kontroly prešli (účet $user, popis, Share nájdené)")
        }

        overlay.show("Instagram: ${ep.channel.name} – zverejňujem…", stopButton())
        phoneSent(ep, PhonePosts.INSTAGRAM)
        tap(share)
        val start = SystemClock.uptimeMillis()
        var gone = 0   // koľko sekúnd za sebou už na obrazovke nie je žiadne tlačidlo Share
        while (!stopped && SystemClock.uptimeMillis() - start < 120_000L) {
            sleepStoppable(1_000)
            if (dlSheet()) continue
            val now = appNodes(IG)
            val noShare = now.isNotEmpty() && byId(now, "/share_button") == null && shareBtn(now) == null
            gone = if (noShare) gone + 1 else 0
            // 23. 11.: „New reel“ môže ostať v texte (napr. lišta nahrávania vo feede), Share zmizne vždy.
            if (noShare && (has(now, "New reel") == null || gone >= 8)) {
                plog("ig: tok zdieľania zmizol${if (gone >= 8) " (Share preč 8 s)" else ""}, počkám 20 s")
                sleepStoppable(20_000)
                dlSheet()
                return SubmitResult(true, "nahrané")
            }
        }
        if (!stopped) logScreen("ig po Share", IG)
        return pfail(if (stopped) "zastavené po kliknutí na Share (výsledok neznámy)" else "tok zdieľania nezmizol do 120 s po Share", clicked = true)
    }
}
