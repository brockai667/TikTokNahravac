package sk.brock.nahravac.hudba

import android.content.Intent
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.SystemClock
import sk.brock.nahravac.hudba.logic.Feed
import sk.brock.nahravac.hudba.logic.FeedParser
import sk.brock.nahravac.hudba.logic.Gates
import sk.brock.nahravac.hudba.logic.Job
import sk.brock.nahravac.hudba.logic.Labels
import sk.brock.nahravac.hudba.logic.Neighbour
import sk.brock.nahravac.hudba.logic.Net
import sk.brock.nahravac.hudba.logic.NextAction
import sk.brock.nahravac.hudba.logic.Planner
import sk.brock.nahravac.hudba.logic.Report
import sk.brock.nahravac.hudba.logic.SoundOutcome
import sk.brock.nahravac.hudba.logic.SoundRules
import sk.brock.nahravac.hudba.logic.SoundSpec
import sk.brock.nahravac.hudba.logic.Titles
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

sealed class Command {
    object Auto : Command()
    object Now : Command()
    object Plan : Command()
    object ScreenLog : Command()
    class SoundTest(val net: Net, val id: String) : Command()
}

/** Rozhodne, či sa smie začať, a odvedie jedno video na jednu sieť. Beží na pracovnom vlákne služby. */
class Runner(private val service: HudbaAccessibilityService, private val overlay: Overlay) {
    private val store = Store(service)
    private var lastNote = ""

    private fun log(message: String) = RunLog.i(service, message)

    /** Dôvod, prečo sa nič nedeje; ten istý sa do denníka nepíše každých 5 minút. */
    private fun note(message: String) {
        if (message != lastNote) log(message)
        lastNote = message
    }

    fun execute(command: Command) {
        try {
            when (command) {
                is Command.Auto -> auto()
                is Command.Now -> now()
                is Command.Plan -> plan()
                is Command.ScreenLog -> screenLog()
                is Command.SoundTest -> soundTest(command)
            }
        } catch (e: Exception) {
            log("chyba: ${e.javaClass.simpleName}: ${e.message}")
        } finally {
            Wake.off()
            RunLog.export(service)
            overlay.hideAfter(8_000)
        }
    }

    private fun today(): String = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())

    private fun loadFeed(): Feed? {
        if (store.feedUrl.isBlank()) {
            note("nie je nastavená adresa feedu")
            return null
        }
        return try {
            val problems = ArrayList<String>()
            val feed = FeedParser.parse(Downloads.text(store.feedUrl), problems)
            problems.forEach { note("feed: $it") }
            feed
        } catch (e: Exception) {
            note("feed sa nedá prečítať: ${e.message}")
            null
        }
    }

    private fun neighbour(): Neighbour = try {
        @Suppress("DEPRECATION")
        val info = service.packageManager.getPackageInfo("sk.brock.nahravac", 0)
        Gates.neighbour(info.versionName)
    } catch (e: PackageManager.NameNotFoundException) {
        Neighbour.NONE
    }

    /** Domovská obrazovka, Brock Terminal a my. */
    private fun allowedFront(): Set<String> {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val launcher = service.packageManager.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)
            ?.activityInfo?.packageName
        return setOfNotNull(launcher, "sk.brock.terminal", service.packageName)
    }

    /**
     * Prečo sa kvôli pôvodnému nahrávaču nesmie začať, alebo null. Platí aj pre „Spustiť teraz“ a skúšku zvuku:
     * jeho časovač sa nepozerá, čo je v popredí, takže by nám vošiel do rozrobeného videa.
     */
    private fun neighbourBlock(): String? {
        if (Nodes.cardOf(service, Driver.NEIGHBOUR)) return "pôvodný nahrávač práve beží"
        return when (neighbour()) {
            Neighbour.MAIN -> {
                val now = Calendar.getInstance()
                val night = Gates.inNightBlock(now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE))
                if (night) "nočné okno hlavného nahrávača (3:30 - 5:30)" else null
            }
            Neighbour.CLIPPING -> {
                val times = try {
                    Gates.clippingTimes(Downloads.text(CLIPPING_FEED))
                } catch (e: Exception) {
                    null
                }
                when {
                    times == null -> "feed klipov sa nedá prečítať, nezačínam"
                    !Gates.clippingClear(times, System.currentTimeMillis()) -> "klipovacia appka má práve termín"
                    else -> null
                }
            }
            Neighbour.NONE -> null
        }
    }

    private fun auto() {
        Downloads.cleanup(service)
        if (!store.auto) return
        val now = Calendar.getInstance()
        if (!Gates.inMinuteWindow(now.get(Calendar.MINUTE))) return
        if (Wake.locked(service)) return note("telefón je zamknutý")
        val battery = service.getSystemService(BatteryManager::class.java)
        if (!Gates.batteryOk(battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY), battery.isCharging)) {
            return note("slabá batéria")
        }
        val quiet = service.quietMs()
        if (quiet != null && quiet < Gates.QUIET_EVENTS_MS) return note("pred chvíľou sa používal TikTok, YouTube, Instagram alebo Chrome")
        neighbourBlock()?.let { return note(it) }
        val feed = loadFeed() ?: return
        val why = ArrayList<String>()
        val job = Planner.next(feed, store, System.currentTimeMillis(), today(), store.appDry, why)
            ?: return note(why.joinToString("; ").ifEmpty { "nie je čo nahrať" })
        if (!Wake.on(service)) return note("obrazovka sa nerozsvietila alebo je zamknutá")
        var front = Nodes.frontPackage(service)
        if (front == null) {
            Nodes.reload(service)
            front = Nodes.frontPackage(service)
        }
        if (!Gates.frontClear(front, allowedFront(), service.quietMs())) return note("v popredí je $front, nezačínam")
        upload(feed, job, false)
    }

    private fun now() {
        if (Wake.locked(service)) return log("telefón je zamknutý")
        neighbourBlock()?.let { return log("nezačínam: $it") }
        val feed = loadFeed() ?: return
        val why = ArrayList<String>()
        val job = Planner.next(feed, store, System.currentTimeMillis(), today(), store.appDry, why)
            ?: return log("nič na nahratie: " + why.joinToString("; "))
        if (!Wake.on(service)) return log("obrazovka sa nerozsvietila")
        upload(feed, job, false)
    }

    private fun plan() {
        val feed = loadFeed() ?: return
        val why = ArrayList<String>()
        val time = System.currentTimeMillis()
        Planner.jobs(feed, time, store.appDry).forEach { log("v okne: ${it.key}, účet ${it.account}") }
        val next = Planner.next(feed, store, time, today(), store.appDry, why)
        log("ďalšie na rade: ${next?.key ?: "nič"}")
        why.distinct().forEach { log("dôvod: $it") }
    }

    private fun screenLog() {
        val front = Nodes.frontPackage(service) ?: return log("nevidno žiadne okno")
        RunLog.tree(service, "obrazovka", Nodes.appNodes(service, front))
        RunLog.screenshot(service, "obrazovka")
    }

    /** Skúška zvuku: vždy bez odoslania, bez ohľadu na termín a históriu. */
    private fun soundTest(command: Command.SoundTest) {
        if (Wake.locked(service)) return log("telefón je zamknutý")
        neighbourBlock()?.let { return log("nezačínam: $it") }
        val feed = loadFeed() ?: return
        val video = feed.videos.firstOrNull { it.id == command.id } ?: return log("vo feede nie je video ${command.id}")
        val channel = feed.channels[video.channel] ?: return log("neznámy kanál ${video.channel}")
        Planner.problem(channel, video, command.net)?.let { return log("${video.id}: $it") }
        if (!Wake.on(service)) return log("obrazovka sa nerozsvietila")
        upload(feed, Job(video, command.net, channel.accounts.getValue(command.net), true), true)
    }

    /** [test] = skúšobný príkaz: nič sa nezapisuje do histórie. */
    private fun upload(feed: Feed, job: Job, test: Boolean) {
        val video = job.video
        val spec = video.sounds[job.net]
        val usable = spec?.let { SoundRules.usable(it) { key -> store.misses(key) } }.orEmpty()
        val useSound = usable.isNotEmpty() && video.videoClean != null
        var variant = if (useSound) "clean" else "full"
        var soundResult = if (spec != null && !useSound) "missing" else "not_checked"
        var seen = ""
        var result = "failed"
        var reason = ""
        val started = SystemClock.elapsedRealtime()
        val driver = Driver(service, overlay)
        driver.deadline = started + RUN_LIMIT_MS

        fun flow(withSound: Boolean): FlowResult = runFlow(feed, driver, job, usable, withSound, test)

        try {
            if (spec != null && !useSound && (spec.required || video.videoFull == null)) {
                result = "skipped_no_sound"
                reason = "zvuk sa nedá použiť a video s hudbou nie je, alebo je zvuk povinný"
            } else {
                driver.status("${job.net.key}: ${video.id}" + if (job.dry) " (skúška)" else "")
                var done = flow(useSound)
                done.sound?.let {
                    soundResult = soundName(it.outcome)
                    seen = it.seen
                }
                if (done.end == End.SOUND) {
                    val outcome = done.sound?.outcome ?: SoundOutcome.UNREADABLE
                    when (SoundRules.next(outcome, spec?.required == true, store.uiTries(job.key))) {
                        NextAction.USE_FULL -> if (useSound && video.videoFull != null) {
                            variant = "full"
                            driver.status("Zvuk sa nepodaril, idem videom s hudbou")
                            done = flow(false)
                        } else {
                            result = "skipped_no_sound"
                            reason = "video s hudbou (video_full) nie je"
                        }
                        NextAction.RETRY_LATER -> {
                            if (!test) store.addUiTry(job.key)
                            result = "retry_later"
                            reason = "editor zvuku nereagoval podľa očakávania"
                        }
                        NextAction.SKIP_NO_SOUND -> {
                            result = "skipped_no_sound"
                            reason = "povinný zvuk chýba"
                        }
                        NextAction.BLOCK, NextAction.CONTINUE -> reason = "cudzí alebo nečitateľný zvuk v editore"
                    }
                }
                when (done.end) {
                    End.SENT -> result = "posted"
                    End.SENT_UNVERIFIED -> result = "sent_unverified"
                    End.DRY_OK -> result = "dry_ok"
                    End.SOUND -> {
                        if (reason.isEmpty()) reason = "ani video s hudbou neprešlo kontrolou zvuku"
                    }
                }
            }
        } catch (e: StopRun) {
            result = if (!job.dry && store.isDone(job.key)) "sent_unverified" else "skipped_busy"
            reason = e.message.orEmpty()
        } catch (e: Exception) {
            result = if (!job.dry && store.isDone(job.key)) "sent_unverified" else "failed"
            reason = e.message ?: e.javaClass.simpleName
        }

        if (result == "failed" || result == "retry_later") {
            RunLog.screenshot(service, "chyba-${job.net.key}")
            if (driver.pkg.isNotEmpty()) RunLog.tree(service, "chyba-${job.net.key}", driver.nodes())
        }
        // home() sám overí, že v popredí je stále naša cieľová appka a nebeží pôvodný nahrávač.
        if (!service.stopRequested && driver.pkg.isNotEmpty()) driver.home()

        if (!test) {
            store.setLastRun(System.currentTimeMillis())
            when (result) {
                "posted", "sent_unverified" -> store.setLastDay(job.accountKey, job.dry, today())
                "dry_ok" -> {
                    // Skúška sa mohla zapnúť až počas behu: ostré video ostáva nehotové, zapíše sa len skúška.
                    store.markDone(Job.key(video.id, job.net, true))
                    store.setLastDay(job.accountKey, true, today())
                }
                "skipped_no_sound" -> store.markDone(job.key)
                "failed" -> store.addTry(job.key)
            }
        }
        RunLog.posted(
            service,
            Report(
                id = video.id,
                net = job.net.key,
                at = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT).format(Date()),
                dry = job.dry || result == "dry_ok",
                result = result,
                variant = variant,
                soundExpected = spec?.let { it.title + " - " + it.artist }.orEmpty(),
                soundSeen = seen,
                soundResult = soundResult,
                afterPost = "unread",
                reason = reason,
                app = BuildConfig.VERSION_NAME,
                tookS = (SystemClock.elapsedRealtime() - started) / 1000,
            ).line(),
        )
        overlay.show("${job.net.key} ${video.id}: $result" + if (reason.isNotEmpty()) " - $reason" else "")
    }

    private fun runFlow(
        feed: Feed,
        d: Driver,
        job: Job,
        specs: List<SoundSpec>,
        withSound: Boolean,
        test: Boolean,
    ): FlowResult {
        val video = job.video
        val clean = withSound || video.videoFull == null
        val url = (if (clean) video.videoClean else video.videoFull) ?: throw FlowFail("chýba adresa videa")
        d.status("Sťahujem video ${video.id}")
        val uri = Downloads.video(
            service,
            url,
            if (clean) video.shaClean else video.shaFull,
            "${video.id}-${if (clean) "clean" else "full"}.mp4",
        )
        val caption = video.captions.getValue(job.net)
        val upload = Upload(
            job = job,
            uri = uri,
            caption = caption,
            title = Titles.youtube(video.titles[job.net] ?: caption.lineSequence().first()),
            specs = specs,
            wantSound = withSound,
            isDry = { job.dry || store.appDry },
            markSent = { !test && store.markDone(job.key) },
        )
        val base = when (job.net) {
            Net.TIKTOK -> Labels.TIKTOK
            Net.INSTAGRAM -> Labels.INSTAGRAM
            Net.YOUTUBE -> Labels.YOUTUBE
        }
        val labels = Labels.merge(base, feed.labels[job.net].orEmpty())
        val step = SoundStep(
            d,
            labels,
            if (job.net == Net.TIKTOK) "tv_top_text" else null,
            { key -> if (!test) store.miss(key) },
            { key -> store.found(key) },
        ) {
            // Je vidno samotný editor? Bez toho sa názov zvuku na obrazovke neráta ako pripojený.
            when (job.net) {
                Net.TIKTOK -> true
                Net.INSTAGRAM -> d.byId("clips_right_action_button") != null
                Net.YOUTUBE -> d.find(listOf("Next")) != null
            }
        }
        return when (job.net) {
            Net.TIKTOK -> TikTokFlow(d, step).run(upload)
            Net.INSTAGRAM -> InstagramFlow(d, step).run(upload)
            Net.YOUTUBE -> YouTubeFlow(d, step, labels).run(upload)
        }
    }

    private fun soundName(outcome: SoundOutcome): String = when (outcome) {
        SoundOutcome.VERIFIED -> "verified"
        SoundOutcome.NONE -> "none"
        SoundOutcome.MISSING -> "missing"
        SoundOutcome.UI_ERROR -> "ui_error"
        SoundOutcome.OTHER_STUCK -> "other"
        SoundOutcome.UNREADABLE -> "unreadable"
    }

    private companion object {
        const val RUN_LIMIT_MS = 10 * 60_000L
        const val CLIPPING_FEED = "https://github.com/brockai667/clipping-media/releases/download/media/tiktok_feed.json"
    }
}
