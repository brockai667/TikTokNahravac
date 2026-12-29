package sk.brock.nahravac

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Služba dostupnosti (predvolene VYPNUTÁ; zapína ju používateľ v systémových nastaveniach).
 *
 * Appka sa "naučí postup" - [Recorder] cez lapač dotykov zaznamená ťuknutia, ktoré používateľ ručne urobí pri jednom
 * nahraní v TikToku, a [Replayer] ich potom prehrá pre ďalšie videá (účet prepína sám). Oboje beží IBA keď to
 * používateľ spustí v appke, alebo v nastavený čas nočné nahrávanie ([NightRun]), ktoré zapína tiež používateľ.
 * Navyše ostala skrytá ladiaca funkcia: výpis stromu obrazovky TikToku do súboru (dlhé podržanie hlavičky v appke).
 */
class TikTokAccessibilityService : AccessibilityService() {

    companion object {
        /** Bežiaca inštancia (nastavená, kým je služba zapnutá a pripojená). */
        @Volatile
        var instance: TikTokAccessibilityService? = null

        val TIKTOK_PACKAGES: Set<String> = TikTokShare.PACKAGES.toSet()

        /** Ako dlho musí byť TikTok súvisle v popredí, kým sa strom uloží (čas na prepnutie na správnu obrazovku). */
        const val DUMP_DELAY_MS = 5_000L

        /** Po tomto čase bez TikToku v popredí sa požiadavka zruší. */
        const val DUMP_TIMEOUT_MS = 120_000L

        private const val POLL_MS = 1_000L
        private const val MAX_NODES = 5_000
        private const val MAX_DEPTH = 60
        private const val NOTIF_CHANNEL = "kalibracia"

        /** Tlačidlo „Zavrieť všetko“ v zozname posledných aplikácií (Samsung One UI a iné launchery). */
        private val CLOSE_ALL = listOf(
            "Close all", "Zavrieť všetko", "Zavrieť všetky", "Zatvoriť všetko", "Zatvoriť všetky",
            "Clear all", "Vymazať všetko", "Zrušiť všetko",
        )

        /** Priebeh odosielania v TikToku: samostatný text „45 %“ alebo krátky text s týmito slovami (malými písmenami). */
        private val UPLOAD_PERCENT = Regex("^\\d{1,3}\\s?%$")
        private val UPLOAD_WORDS = listOf("posting", "uploading", "uverejňuje", "nahráva sa", "odosiela")

        /** TikTok musí byť takto dlho bez priebehu odosielania, kým sa zavrie. */
        private const val UPLOAD_IDLE_MS = 8_000L

        /** Zhasnutie telefónu: najviac toľko pokusov a po každom sa takto dlho čaká, či obrazovka zhasla. */
        private const val OFF_TRIES = 3
        private const val OFF_WAIT_MS = 3_000L
    }

    private val handler = Handler(Looper.getMainLooper())
    private var tiktokSince = 0L
    private val pollRunnable = Runnable { tick() }

    private var overlay: Overlay? = null
    private var replayer: Replayer? = null

    /** Platnosť naplánovaného zhasnutia ([screenOffLater]); nový beh ho zruší. */
    private val offToken = AtomicInteger()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // Hlasitosť sa tu zámerne nevracia: keď proces spadne počas nočného behu a systém službu spustí znova, TikTok
        // môže ešte hrať v popredí. Vráti ju otvorenie appky, štart telefónu alebo ďalší nočný beh.
        val o = Overlay(this)
        overlay = o
        replayer = Replayer(this, o)
        if (Store.dumpRequestedAt(this) > 0L) startDumpWatch()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Učenie už nepočúva udalosti kliknutí (TikTok ich často neposiela) - dotyky zachytáva lapač v [Overlay].
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        shutDown()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        shutDown()
        super.onDestroy()
    }

    private fun shutDown() {
        instance = null
        handler.removeCallbacks(pollRunnable)
        replayer?.stop()
        replayer = null
        overlay?.destroy()
        overlay = null
    }

    // ------------------------------------------------------------------
    // Učenie a automatické nahrávanie (volá appka)
    // ------------------------------------------------------------------

    /** Niečo práve beží (učenie alebo prehrávanie). */
    fun isBusy(): Boolean = replayer?.running == true

    /**
     * Spustí učenie postupu na epizóde [ep] s popisom [caption]: prepne účet, otvorí TikTok a nahráva dotyky.
     * False, ak je služba zaneprázdnená.
     */
    fun startRecording(ep: Episode, caption: String): Boolean {
        if (isBusy()) return false
        val r = replayer ?: return false
        offToken.incrementAndGet()
        return r.learn(ep, caption)
    }

    /**
     * Stiahne a nahrá všetky položky po jednej; False, ak je služba zaneprázdnená. [unattended] = nočný beh
     * (nič sa nepýta ani neučí), [onFinish] dostane výsledok (na pracovnom vlákne).
     */
    fun runAll(
        items: List<Replayer.Item>,
        unattended: Boolean = false,
        onFinish: ((Replayer.Report) -> Unit)? = null,
    ): Boolean {
        if (isBusy()) return false
        val r = replayer ?: return false
        offToken.incrementAndGet()
        return r.runAll(items, unattended, onFinish)
    }

    /** Zastaví bežiace nahrávanie (nočný strážca času: [byUser] = false). */
    fun stopRun(byUser: Boolean) {
        replayer?.stop(byUser)
    }

    /** Skryje kartu (a s ňou príznak „obrazovka nezhasne“). */
    fun hideOverlay() {
        overlay?.hide()
    }

    /** Čas (uptime ms) posledného dotyku karty používateľom; 0 = žiadny. */
    fun overlayTouchedAt(): Long = overlay?.touchedAt ?: 0L

    // ------------------------------------------------------------------
    // Zhasnutie telefónu po nahrávaní
    // ------------------------------------------------------------------

    /**
     * Zhasne a zamkne telefón (Android 9+) a overí, že obrazovka naozaj zhasla (najviac [OFF_TRIES] pokusy).
     * True = nesvieti. Úplne vypnúť telefón appka nevie a ani nesmie: o 4:00 by sa už sám nezobudil.
     * Volať mimo hlavného vlákna.
     */
    fun screenOff(): Boolean {
        val pm = getSystemService(PowerManager::class.java)
        for (i in 1..OFF_TRIES) {
            if (!pm.isInteractive) return true
            if (Build.VERSION.SDK_INT < 28) return false
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
            val end = SystemClock.uptimeMillis() + OFF_WAIT_MS
            while (pm.isInteractive && SystemClock.uptimeMillis() < end) Thread.sleep(100)
        }
        return !pm.isInteractive
    }

    /**
     * Po ručnom nahrávaní: o [ms] telefón zhasne - ale nie, keď ho niekto používa (ťukol na kartu, otvoril inú appku)
     * alebo sa medzitým spustilo niečo nové.
     */
    fun screenOffLater(ms: Long) {
        val since = SystemClock.uptimeMillis()
        val token = offToken.incrementAndGet()
        val front = frontPackage()
        handler.postDelayed({
            val now = frontPackage()
            val used = overlayTouchedAt() > since || (front != null && now != null && now != front)
            if (instance === this && token == offToken.get() && !isBusy() && !used) {
                Thread {
                    try {
                        screenOff()
                    } catch (e: Exception) {
                    }
                }.start()
            }
        }, ms)
    }

    /** Balík appky, ktorá je práve v popredí (null = nedá sa zistiť). */
    private fun frontPackage(): String? = try {
        rootInActiveWindow?.packageName?.toString()
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------------
    // Zavretie TikToku po nahrávaní
    // ------------------------------------------------------------------

    /**
     * Po nahrávaní zavrie TikTok, aby neostal otvorený (a ani naša appka v popredí). Služba dostupnosti nevie appku
     * vynútene zastaviť, preto: najprv počká (najviac [waitUploadMs]), kým TikTok nič neodosiela - ak stále odosiela,
     * len prejde na plochu (video sa nesmie prerušiť); inak plocha → zoznam posledných aplikácií → „Zavrieť všetko“
     * (keď sa tlačidlo nenájde, len plocha) → plocha → killBackgroundProcesses pre balíky TikToku.
     * Volať mimo hlavného vlákna; nikdy nehádže. [cancelled] = Stop (nič sa nezavrie, vráti null).
     * Vráti krátky popis, čo sa urobilo (do priebehu a diagnostiky).
     */
    fun closeTikTok(waitUploadMs: Long, cancelled: () -> Boolean = { false }): String? {
        val log = ArrayList<String>()
        try {
            val idle = waitUploadIdle(waitUploadMs, cancelled) ?: return null
            performGlobalAction(GLOBAL_ACTION_HOME)
            Thread.sleep(800)
            if (!idle) return "TikTok ešte odosiela – len plocha, nezatvorený"
            if (Unlock.isLocked(this)) {
                log.add("obrazovka zamknutá – len plocha")
            } else if (performGlobalAction(GLOBAL_ACTION_RECENTS)) {
                Thread.sleep(1_200)
                val button = findCloseAll(3_000L)
                if (button != null && tapNode(button)) {
                    log.add("posledné aplikácie: „${Nodes.label(button) ?: ""}“")
                    Thread.sleep(1_000)
                } else {
                    log.add("„Zavrieť všetko“ sa nenašlo – len plocha")
                }
                performGlobalAction(GLOBAL_ACTION_HOME)
                Thread.sleep(500)
            } else {
                log.add("zoznam posledných aplikácií sa neotvoril")
            }
            log.add("killBackgroundProcesses: ${killTikTok()}")
        } catch (e: Exception) {
            try {
                performGlobalAction(GLOBAL_ACTION_HOME)
            } catch (e2: Exception) {
            }
            log.add("chyba ${e.javaClass.simpleName}")
        }
        return log.joinToString(" · ")
    }

    /** Odosiela TikTok práve video? (priebeh „45 %“ / Posting… v jeho oknách) */
    private fun tiktokUploading(): Boolean = try {
        Nodes.collect(Nodes.tiktokRoots(this)).any { n ->
            n.isVisibleToUser && listOfNotNull(Nodes.ownText(n), Nodes.ownDesc(n)).any { l ->
                UPLOAD_PERCENT.matches(l) || (l.length <= 40 && UPLOAD_WORDS.any { l.lowercase(Locale.ROOT).contains(it) })
            }
        }
    } catch (e: Exception) {
        false
    }

    /** Čaká, kým TikTok [UPLOAD_IDLE_MS] nič neodosiela: true = pokoj, false = po [maxMs] stále odosiela, null = Stop. */
    private fun waitUploadIdle(maxMs: Long, cancelled: () -> Boolean): Boolean? {
        val start = SystemClock.uptimeMillis()
        var idleSince = start
        while (true) {
            if (cancelled()) return null
            val now = SystemClock.uptimeMillis()
            if (tiktokUploading()) idleSince = now
            if (now - idleSince >= UPLOAD_IDLE_MS) return true
            if (now - start >= maxMs) return false
            Thread.sleep(500)
        }
    }

    /** Tlačidlo „Zavrieť všetko“ v otvorenom zozname posledných aplikácií (nie v TikToku ani v našej appke). */
    private fun findCloseAll(timeoutMs: Long): AccessibilityNodeInfo? {
        val end = SystemClock.uptimeMillis() + timeoutMs
        while (true) {
            val roots = try {
                windows.mapNotNull { w ->
                    try {
                        w.root
                    } catch (e: Exception) {
                        null
                    }
                }.filter { r ->
                    val pkg = r.packageName?.toString()
                    pkg != null && pkg !in TIKTOK_PACKAGES && pkg != packageName
                }
            } catch (e: Exception) {
                emptyList()
            }
            val node = try {
                Nodes.collect(roots).firstOrNull { n ->
                    n.isVisibleToUser &&
                        listOfNotNull(Nodes.ownText(n), Nodes.ownDesc(n)).any { l -> CLOSE_ALL.any { it.equals(l, ignoreCase = true) } }
                }
            } catch (e: Exception) {
                null
            }
            if (node != null) return node
            if (SystemClock.uptimeMillis() >= end) return null
            Thread.sleep(300)
        }
    }

    /** ACTION_CLICK na klikateľný uzol (alebo predka); inak ťuk gestom do stredu. */
    private fun tapNode(node: AccessibilityNodeInfo): Boolean {
        val target = Nodes.clickableAncestor(node)
        val clicked = target != null && try {
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (e: Exception) {
            false
        }
        if (clicked) return true
        val r = Nodes.bounds(node)
        if (r.isEmpty) return false
        val gesture = try {
            GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }, 0, Recorder.TAP_MS))
                .build()
        } catch (e: Exception) {
            return false
        }
        handler.post {
            try {
                dispatchGesture(gesture, null, null)
            } catch (e: Exception) {
            }
        }
        return true
    }

    /**
     * killBackgroundProcesses pre nainštalované balíky TikToku (TikTok je už na pozadí). Pozor: od Androidu 14 pri
     * targetSdk 34 systém takto zabije len procesy vlastnej appky - vtedy zaberie len „Zavrieť všetko“.
     */
    private fun killTikTok(): Int {
        val am = getSystemService(ActivityManager::class.java) ?: return 0
        var n = 0
        for (pkg in TIKTOK_PACKAGES) {
            try {
                am.killBackgroundProcesses(pkg)
                n++
            } catch (e: Exception) {
            }
        }
        return n
    }

    // ------------------------------------------------------------------
    // Výpis stromu obrazovky (ladenie)
    // ------------------------------------------------------------------

    /** Zavolá appka po nastavení príznaku (alebo sa zavolá po pripojení služby). */
    fun startDumpWatch() {
        tiktokSince = 0L
        handler.removeCallbacks(pollRunnable)
        handler.post(pollRunnable)
    }

    private fun tick() {
        val requestedAt = Store.dumpRequestedAt(this)
        if (requestedAt == 0L) {
            tiktokSince = 0L
            return
        }
        val now = System.currentTimeMillis()
        if (now - requestedAt > DUMP_TIMEOUT_MS) {
            Store.clearDump(this)
            toast(getString(R.string.toast_dump_timeout))
            return
        }

        val root = rootInActiveWindow
        val pkg = root?.packageName?.toString()
        if (root != null && pkg != null && pkg in TIKTOK_PACKAGES) {
            if (tiktokSince == 0L) tiktokSince = now
            if (now - tiktokSince >= DUMP_DELAY_MS) {
                Store.clearDump(this)
                tiktokSince = 0L
                try {
                    val file = dumpTree(root)
                    toast(getString(R.string.toast_dump_saved, file.absolutePath))
                    notifyDump(file)
                } catch (e: Exception) {
                    toast(getString(R.string.toast_dump_failed, e.message ?: e.javaClass.simpleName))
                }
                return
            }
        } else {
            tiktokSince = 0L
        }
        handler.postDelayed(pollRunnable, POLL_MS)
    }

    private fun dumpTree(root: AccessibilityNodeInfo): File {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(Dumps.dir(this), "tiktok-tree-$stamp.txt")
        val metrics = resources.displayMetrics
        val sb = StringBuilder()
        sb.append("# TikTok Nahravac - strom obrazovky\n")
        sb.append("# cas: $stamp\n")
        sb.append("# balik: ${root.packageName}\n")
        sb.append("# zariadenie: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
        sb.append("# obrazovka: ${metrics.widthPixels}x${metrics.heightPixels} px, hustota ${metrics.density}\n")
        sb.append("# format (odsadenie = hlbka): trieda | text | desc (contentDescription) | id (viewIdResourceName) | bounds | clickable\n")

        var count = 0
        fun walk(node: AccessibilityNodeInfo, depth: Int) {
            if (count >= MAX_NODES || depth > MAX_DEPTH) return
            count++
            val r = Rect()
            node.getBoundsInScreen(r)
            sb.append("  ".repeat(depth))
                .append("${node.className} | text=${quote(node.text)} | desc=${quote(node.contentDescription)}")
                .append(" | id=${node.viewIdResourceName} | bounds=${r.toShortString()} | clickable=${node.isClickable}\n")
            for (i in 0 until node.childCount) {
                val child = node.getChild(i) ?: continue
                walk(child, depth + 1)
                safeRecycle(child)
            }
        }
        walk(root, 0)
        if (count >= MAX_NODES) sb.append("# ... orezané na $MAX_NODES uzlov\n")

        file.writeText(sb.toString(), Charsets.UTF_8)
        return file
    }

    private fun quote(s: CharSequence?): String =
        if (s == null) "null" else "\"" + s.toString().replace("\n", "\\n") + "\""

    @Suppress("DEPRECATION")
    private fun safeRecycle(node: AccessibilityNodeInfo) {
        // Od Androidu 13 je recycle() no-op; na starších uvoľní uzol.
        if (Build.VERSION.SDK_INT < 33) node.recycle()
    }

    private fun notifyDump(file: File) {
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(NOTIF_CHANNEL, getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_DEFAULT)
            )
            val open = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
            val notification = Notification.Builder(this, NOTIF_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle(getString(R.string.notif_dump_title))
                .setContentText(file.absolutePath)
                .setStyle(Notification.BigTextStyle().bigText(file.absolutePath))
                .setContentIntent(open)
                .setAutoCancel(true)
                .build()
            nm.notify(1001, notification)
        } catch (e: Exception) {
            // bez povolenia na notifikácie ostane aspoň toast
        }
    }

    private fun toast(msg: String) {
        Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
    }
}
