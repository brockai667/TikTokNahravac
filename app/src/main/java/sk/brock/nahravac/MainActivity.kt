package sk.brock.nahravac

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private sealed class ChannelState {
        object Loading : ChannelState()
        data class Ok(val episodes: List<Episode>) : ChannelState()
        data class Error(val message: String) : ChannelState()
    }

    private companion object {
        const val REQ_NOTIFICATIONS = 1
        const val REQ_STORAGE = 2
    }

    private lateinit var container: LinearLayout
    private lateinit var tvTikTok: TextView
    private lateinit var tvA11y: TextView
    private lateinit var tvMacro: TextView
    private lateinit var tvSummary: TextView
    private lateinit var btnRunAll: Button
    private lateinit var tvLastDownload: TextView
    private lateinit var btnOpenGallery: Button
    private lateinit var swNight: Switch
    private lateinit var btnNightTime: Button
    private lateinit var btnPin: Button
    private lateinit var tvNightResult: TextView
    private lateinit var btnUpdate: Button

    /** Práve beží kontrola / sťahovanie aktualizácie. */
    private var updateBusy = false

    private var channels: List<Channel> = emptyList()
    private var channelsError: String? = null
    private val states = LinkedHashMap<String, ChannelState>()

    /** Načítanie epizód (sieť, 2 vlákna) a sťahovanie videí (po jednom). */
    private val executor: ExecutorService = Executors.newFixedThreadPool(2)
    private val downloader: ExecutorService = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())

    /** Kľúče epizód, ktoré sa práve sťahujú / sťahovanie zlyhalo. */
    private val downloading = HashSet<String>()
    private val failed = HashSet<String>()

    /** Dialóg s priebehom sťahovania (null = nezobrazený). */
    private var downloadDialog: AlertDialog? = null

    /** Čo sa má spustiť po udelení povolenia úložiska (Android 8-9). */
    private var afterStorage: (() -> Unit)? = null
    private var macroSteps: List<Step> = emptyList()

    /** Veľké tlačidlo práve obnovuje zoznamy (text "Načítavam…" sa nemá prepísať). */
    private var runAllBusy = false

    /** Kanály s rozbalenými "Viac možností". */
    private val expanded = HashSet<String>()

    // ------------------------------------------------------------------
    // Životný cyklus
    // ------------------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        container = findViewById(R.id.container)
        tvTikTok = findViewById(R.id.tvTikTok)
        tvA11y = findViewById(R.id.tvA11y)
        tvMacro = findViewById(R.id.tvMacro)
        tvSummary = findViewById(R.id.tvSummary)
        btnRunAll = findViewById(R.id.btnRunAll)
        tvLastDownload = findViewById(R.id.tvLastDownload)
        btnOpenGallery = findViewById(R.id.btnOpenGallery)

        findViewById<Button>(R.id.btnRefresh).setOnClickListener { refresh() }
        btnOpenGallery.setOnClickListener { openLastDownload() }
        findViewById<Button>(R.id.btnA11ySettings).setOnClickListener { openAccessibilitySettings() }
        findViewById<Button>(R.id.btnShowMacro).setOnClickListener { showMacro() }
        findViewById<Button>(R.id.btnClearMacro).setOnClickListener { confirmClearMacro() }
        findViewById<Button>(R.id.btnDiag).setOnClickListener { shareDiagnostics() }
        btnRunAll.setOnClickListener { onRunAllClicked() }
        btnUpdate = findViewById(R.id.btnUpdate)
        btnUpdate.setOnClickListener { checkUpdate() }

        swNight = findViewById(R.id.swNight)
        btnNightTime = findViewById(R.id.btnNightTime)
        btnPin = findViewById(R.id.btnPin)
        tvNightResult = findViewById(R.id.tvNightResult)
        btnNightTime.setOnClickListener { pickNightTime() }
        btnPin.setOnClickListener { showPinDialog() }
        findViewById<Button>(R.id.btnTestUnlock).setOnClickListener { confirmTestUnlock() }

        // Skrytá ladiaca funkcia: dlhé podržanie hlavičky = výpis stromu obrazovky TikToku, stavu služby = zdieľať výpis.
        tvTikTok.setOnLongClickListener {
            requestDump()
            true
        }
        tvA11y.setOnLongClickListener {
            shareLastDump()
            true
        }

        askNotificationPermission()
        // Po vynútenom zastavení appky systém budíky zmaže.
        NightRun.schedule(this)
        try {
            channels = Repo.loadChannels(this)
        } catch (e: Exception) {
            channelsError = e.message ?: e.javaClass.simpleName
        }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        // Po spadnutom behu alebo po noci, na konci ktorej ešte niečo hralo; počas behu nerobí nič.
        Silence.restoreIfPending(this)
        updateHeader()
        updateNight()
        render() // stav sa mohol zmeniť, kým appka bola na pozadí
    }

    override fun onDestroy() {
        dismissDownloadDialog()
        executor.shutdownNow()
        downloader.shutdownNow()
        super.onDestroy()
    }

    // ------------------------------------------------------------------
    // Hlavička a sekcia automatického nahrávania
    // ------------------------------------------------------------------

    private fun updateHeader() {
        val pkg = TikTokShare.installedPackage(this)
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (e: Exception) {
            "?"
        }
        val tiktok = if (pkg != null) getString(R.string.tiktok_pkg, pkg) else getString(R.string.tiktok_missing)
        tvTikTok.text = getString(R.string.header_version, version, tiktok)

        val a11yOn = isAccessibilityServiceEnabled()
        tvA11y.setText(if (a11yOn) R.string.a11y_status_on else R.string.a11y_status_off)

        macroSteps = Macro.load(this)
        val switchSteps = Macro.loadSwitch(this)
        val upload = if (macroSteps.isEmpty()) {
            getString(R.string.macro_none)
        } else {
            getString(R.string.macro_count, Macro.stepsText(macroSteps.size))
        }
        val switch = if (switchSteps.isEmpty()) {
            getString(R.string.switch_none)
        } else {
            getString(R.string.switch_count, Macro.stepsText(switchSteps.size))
        }
        tvMacro.text = upload + "\n" + switch
    }

    private fun showMacro() {
        val steps = Macro.load(this)
        val switchSteps = Macro.loadSwitch(this)
        val upload = if (steps.isEmpty()) {
            getString(R.string.macro_none)
        } else {
            steps.mapIndexed { i, s -> Macro.describe(s, i + 1, withScreen = true) }.joinToString("\n")
        }
        val switch = if (switchSteps.isEmpty()) {
            getString(R.string.switch_none)
        } else {
            switchSteps.mapIndexed { i, s -> Macro.describe(s, i + 1, withScreen = true) }.joinToString("\n")
        }
        val text = getString(R.string.macro_dialog_upload) + "\n" + upload + "\n\n" +
            getString(R.string.macro_dialog_switch) + "\n" + switch
        AlertDialog.Builder(this)
            .setTitle(R.string.macro_dialog_title)
            .setMessage(text)
            .setPositiveButton(R.string.btn_close, null)
            .show()
    }

    private fun confirmClearMacro() {
        if (Macro.load(this).isEmpty() && Macro.loadSwitch(this).isEmpty()) {
            toast(getString(R.string.macro_none))
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.clear_title)
            .setMessage(R.string.clear_text)
            .setPositiveButton(R.string.btn_delete) { _, _ ->
                Macro.clear(this)
                updateHeader()
                render()
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    /** Pre každý kanál (v poradí z channels.json) najnovší diel, ktorý ešte nie je označený ako hotový. */
    private fun newestNotDone(): List<Episode> = Feeds.newestNotDone(this, channels) { loadedEpisodes(it) }

    /** Načítané diely kanála; null = načítava sa alebo chyba. */
    private fun loadedEpisodes(ch: Channel): List<Episode>? = (states[ch.name] as? ChannelState.Ok)?.episodes

    /**
     * Jediné tlačidlo: skontroluje službu dostupnosti a TikTok, obnoví zoznamy všetkých kanálov a potom
     * buď (bez naučeného postupu) ponúkne naučenie na prvom novom diele, alebo nahrá nové diely všetkých kanálov.
     */
    private fun onRunAllClicked() {
        if (!isAccessibilityServiceEnabled() || TikTokAccessibilityService.instance == null) {
            toast(getString(R.string.toast_a11y_not_enabled), long = true)
            openAccessibilitySettings()
            return
        }
        if (TikTokShare.installedPackage(this) == null) {
            toast(getString(R.string.toast_tiktok_missing), long = true)
            return
        }
        btnRunAll.isEnabled = false
        runAllBusy = true
        btnRunAll.setText(R.string.loading)
        refresh {
            btnRunAll.isEnabled = true
            runAllBusy = false
            updateSummary()
            if (Macro.load(this).isEmpty()) {
                val first = newestNotDone().firstOrNull()
                if (first == null) {
                    toast(getString(R.string.toast_no_new))
                } else {
                    toast(getString(R.string.toast_learn_first), long = true)
                    learnEpisode(first)
                }
            } else {
                runNewEpisodes()
            }
        }
    }

    /** Pre každý kanál najnovší diel, ktorý ešte nie je označený ako hotový. */
    private fun runNewEpisodes() {
        val items = newestNotDone()
        if (items.isEmpty()) {
            toast(getString(R.string.toast_no_new))
            return
        }
        startAuto(items)
    }

    /** Spustí automatické nahrávanie (stiahnutie + prehranie postupu) pre dané epizódy. */
    private fun startAuto(episodes: List<Episode>) {
        val svc = TikTokAccessibilityService.instance
        if (svc == null) {
            toast(getString(R.string.toast_a11y_not_enabled), long = true)
            openAccessibilitySettings()
            return
        }
        if (Macro.load(this).isEmpty()) {
            toast(getString(R.string.toast_no_macro), long = true)
            return
        }
        if (TikTokShare.installedPackage(this) == null) {
            toast(getString(R.string.toast_tiktok_missing), long = true)
            return
        }
        withStorage {
            val started = svc.runAll(episodes.map { Replayer.Item(it, it.text) })
            toast(getString(if (started) R.string.toast_auto_started else R.string.toast_busy), long = true)
        }
    }


    // ------------------------------------------------------------------
    // Nočné nahrávanie
    // ------------------------------------------------------------------

    /** Prepínač, čas, PIN a výsledok poslednej noci. */
    private fun updateNight() {
        swNight.setOnCheckedChangeListener(null)
        swNight.isChecked = Store.isNightOn(this)
        swNight.setOnCheckedChangeListener { _, on -> onNightSwitch(on) }
        btnNightTime.text = getString(R.string.night_time, hhmm(Store.nightMinutes(this)))
        btnPin.setText(if (PinStore.has(this)) R.string.pin_change else R.string.pin_enter)

        val lines = ArrayList<String>()
        if (Store.isNightPinBad(this)) lines.add(getString(R.string.night_pin_bad))
        if (Store.isNightOn(this)) {
            val at = NightRun.nextTrigger(Store.nightMinutes(this))
            lines.add(getString(R.string.night_next, SimpleDateFormat("d.M. HH:mm", Locale.ROOT).format(Date(at))))
            if (!NightRun.canExact(this)) lines.add(getString(R.string.night_inexact))
        } else {
            lines.add(getString(R.string.night_off))
        }
        val result = Store.nightResult(this)
        if (result != null) {
            val at = Store.nightResultAt(this)
            val whenText = if (at > 0) SimpleDateFormat("d.M. HH:mm", Locale.ROOT).format(Date(at)) else "?"
            lines.add(getString(R.string.night_last, whenText, result))
        }
        tvNightResult.text = lines.joinToString("\n")
    }

    private fun hhmm(minutes: Int): String = String.format(Locale.ROOT, "%d:%02d", minutes / 60, minutes % 60)

    private fun onNightSwitch(on: Boolean) {
        if (on && Unlock.keyguard(this).isDeviceSecure && (!PinStore.has(this) || Store.isNightPinBad(this))) {
            // Bez PINu by sa zamknutý telefón neodomkol: najprv PIN, zapne sa po uložení.
            showPinDialog(enableAfter = true)
            updateNight()
            return
        }
        Store.setNightOn(this, on)
        NightRun.schedule(this)
        if (on) {
            askNotificationPermission()
            if (Macro.load(this).isEmpty()) toast(getString(R.string.toast_night_need_macro), long = true)
            else toast(getString(R.string.toast_night_on, hhmm(Store.nightMinutes(this))), long = true)
            if (!NightRun.canExact(this) && Build.VERSION.SDK_INT >= 31) {
                try {
                    startActivity(
                        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName"))
                    )
                } catch (e: Exception) {
                    // nastavenie nie je dostupné, ostane nepresný budík
                }
            }
        }
        updateNight()
    }

    private fun pickNightTime() {
        val m = Store.nightMinutes(this)
        TimePickerDialog(this, { _, h, min ->
            Store.setNightMinutes(this, h * 60 + min)
            NightRun.schedule(this)
            updateNight()
        }, m / 60, m % 60, true).show()
    }

    /**
     * Zadanie PINu: dvakrát, skryté znaky, bez návrhov a automatického vypĺňania, okno chránené pred snímkou obrazovky.
     * PIN sa nikde nezobrazuje ani neloguje; po uložení sa polia vymažú.
     */
    private fun showPinDialog(enableAfter: Boolean = false) {
        val d = resources.displayMetrics.density
        val pad = (20 * d).toInt()
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, (8 * d).toInt(), pad, 0)
            if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        val info = TextView(this).apply {
            setText(R.string.pin_info)
            setPadding(0, 0, 0, (8 * d).toInt())
        }
        val letters = CheckBox(this).apply { setText(R.string.pin_letters) }
        val pin1 = pinField(R.string.pin_hint1, letters = false)
        val pin2 = pinField(R.string.pin_hint2, letters = false)
        letters.setOnCheckedChangeListener { _, on ->
            val type = pinInputType(on)
            pin1.inputType = type
            pin2.inputType = type
        }
        box.addView(info)
        box.addView(pin1)
        box.addView(pin2)
        box.addView(letters)

        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.pin_title)
            .setView(box)
            .setPositiveButton(R.string.pin_save, null) // obsluha nižšie, aby sa dialóg pri chybe nezavrel
            .setNegativeButton(R.string.btn_cancel) { _, _ -> wipeField(pin1); wipeField(pin2) }
        if (PinStore.has(this)) {
            builder.setNeutralButton(R.string.pin_clear) { _, _ ->
                wipeField(pin1)
                wipeField(pin2)
                PinStore.clear(this)
                Store.setNightOn(this, false)
                NightRun.cancel(this)
                toast(getString(R.string.toast_pin_cleared))
                updateNight()
            }
        }
        val dialog = builder.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.setOnDismissListener { wipeField(pin1); wipeField(pin2) }
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val a = fieldChars(pin1)
            val b = fieldChars(pin2)
            try {
                when {
                    a.size < 4 -> toast(getString(R.string.toast_pin_short))
                    !a.contentEquals(b) -> toast(getString(R.string.toast_pin_mismatch))
                    else -> {
                        try {
                            PinStore.save(this, a)
                            Store.setNightPinBad(this, false)
                            toast(getString(R.string.toast_pin_saved))
                            dialog.dismiss()
                            if (enableAfter) onNightSwitch(true) else if (Store.isNightOn(this)) NightRun.schedule(this)
                        } catch (e: Exception) {
                            // Len typ chyby, nikdy obsah (PIN).
                            toast(getString(R.string.toast_pin_failed, e.javaClass.simpleName), long = true)
                        }
                    }
                }
            } finally {
                PinStore.wipe(a)
                PinStore.wipe(b)
            }
            updateNight()
        }
    }

    private fun pinInputType(letters: Boolean): Int =
        if (letters) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        } else {
            InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        }

    private fun pinField(hint: Int, letters: Boolean): EditText = EditText(this).apply {
        setHint(hint)
        inputType = pinInputType(letters)
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        isSaveEnabled = false // PIN sa neukladá do stavu aktivity
        if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    }

    /** Znaky z poľa bez vytvorenia String-u (volajúci ich po použití vymaže). */
    private fun fieldChars(field: EditText): CharArray {
        val t = field.text ?: return CharArray(0)
        val out = CharArray(t.length)
        t.getChars(0, t.length, out, 0)
        return out
    }

    private fun wipeField(field: EditText) {
        try {
            field.text?.clear()
        } catch (e: Exception) {
        }
    }

    /** „Vyskúšať odomknutie“: o 60 s rozsvieti a odomkne (jeden pokus), plocha, zamknutie; výsledok v notifikácii. */
    private fun confirmTestUnlock() {
        if (TikTokAccessibilityService.instance == null) {
            toast(getString(R.string.toast_a11y_not_enabled), long = true)
            openAccessibilitySettings()
            return
        }
        if (Unlock.keyguard(this).isDeviceSecure && !PinStore.has(this)) {
            showPinDialog()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.test_title)
            .setMessage(R.string.test_text)
            .setPositiveButton(R.string.test_start) { _, _ ->
                askNotificationPermission()
                toast(getString(if (NightRun.testUnlock(this)) R.string.toast_test_started else R.string.toast_night_busy), long = true)
            }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    // ------------------------------------------------------------------
    // Načítanie a vykreslenie
    // ------------------------------------------------------------------

    /** Obnoví epizódy všetkých podporovaných kanálov; [onComplete] sa zavolá na hlavnom vlákne, keď sa všetky dokončili (úspech aj chyba). */
    private fun refresh(onComplete: (() -> Unit)? = null) {
        states.clear()
        channels.forEach { states[it.name] = ChannelState.Loading }
        render()
        val supported = channels.filter { Repo.isSupported(it) }
        if (supported.isEmpty()) {
            if (onComplete != null) ui.post { if (!isDestroyed) onComplete() }
            return
        }
        var left = supported.size // mení sa len na hlavnom vlákne
        supported.forEach { ch ->
            executor.execute {
                val state: ChannelState = try {
                    ChannelState.Ok(Feeds.fetch(ch))
                } catch (e: Exception) {
                    ChannelState.Error(e.message ?: e.javaClass.simpleName)
                }
                ui.post {
                    if (!isDestroyed) {
                        states[ch.name] = state
                        render()
                        left--
                        if (left == 0) onComplete?.invoke()
                    }
                }
            }
        }
    }

    /** Riadok "Posledné stiahnutie" + tlačidlo na otvorenie videa; bez stiahnutia sú oba skryté. */
    private fun updateLastDownload() {
        val summary = Store.getLastDownload(this)
        if (summary == null) {
            tvLastDownload.visibility = View.GONE
            btnOpenGallery.visibility = View.GONE
            return
        }
        val at = Store.getLastDownloadAt(this)
        val whenText = if (at > 0) " (" + SimpleDateFormat("d.M. HH:mm", Locale.ROOT).format(Date(at)) + ")" else ""
        tvLastDownload.text = getString(R.string.last_download, summary + whenText)
        tvLastDownload.visibility = View.VISIBLE
        btnOpenGallery.visibility = View.VISIBLE
    }

    private fun render() {
        updateLastDownload()
        updateSummary()
        container.removeAllViews()
        channelsError?.let {
            container.addView(textLine(getString(R.string.channels_error, it)))
            return
        }
        if (channels.isEmpty()) {
            container.addView(textLine(getString(R.string.no_channels)))
            return
        }
        for (ch in channels) container.addView(channelView(ch))
    }

    /**
     * Riadok nad veľkým tlačidlom ("Na nahratie: N (…)" / "Všetko je nahraté ✔") a text tlačidla s počtom videí.
     * Kým sa zoznamy načítavajú, ostane všeobecný text.
     */
    private fun updateSummary() {
        if (channelsError != null || channels.isEmpty()) {
            tvSummary.visibility = View.GONE
            return
        }
        tvSummary.visibility = View.VISIBLE
        val supported = channels.filter { Repo.isSupported(it) }
        val loading = supported.any { ch ->
            val st = states[ch.name]
            st == null || st == ChannelState.Loading
        }
        if (loading) {
            tvSummary.setText(R.string.summary_loading)
            if (!runAllBusy) btnRunAll.setText(R.string.btn_run_all)
            return
        }
        val pending = newestNotDone()
        var text = if (pending.isEmpty()) {
            getString(R.string.summary_all_done)
        } else {
            getString(R.string.summary_pending, pending.size, pending.joinToString(", ") { "${it.channel.name} #${it.number}" })
        }
        val errors = supported.filter { states[it.name] is ChannelState.Error }
        if (errors.isNotEmpty()) text += "\n" + getString(R.string.summary_errors, errors.joinToString(", ") { it.name })
        // Tiché fabriky (nový diel neprišiel > 3 dni) nie sú chyba nahrávania - appka nemá čo nahrať.
        val loaded = supported.mapNotNull { ch -> loadedEpisodes(ch)?.let { ch to it } }
        if (loaded.isNotEmpty()) {
            val silent = loaded.filter { Feeds.isSilent(it.second) }
            val fresh = loaded.size - silent.size
            text += "\n" + getString(
                R.string.summary_factories, fresh, Feeds.zZo(loaded.size), loaded.size, channelsWord(loaded.size),
            )
            if (silent.isNotEmpty()) text += "\n" + getString(R.string.summary_silent, Feeds.silentText(silent))
        }
        tvSummary.text = text
        if (!runAllBusy) btnRunAll.text = runAllText(pending.size)
    }

    /** "▶ Nahrať 1 video / 3 videá / 5 videí na TikTok". */
    private fun runAllText(n: Int): String {
        val word = when (n) {
            1 -> "video"
            in 2..4 -> "videá"
            else -> "videí"
        }
        return getString(R.string.btn_run_n, n, word)
    }

    /** „1 kanála“ / „2 kanálov“ (genitív po „z/zo“). */
    private fun channelsWord(n: Int): String = if (n == 1) "kanála" else "kanálov"

    private fun textLine(text: String): TextView = TextView(this).apply {
        this.text = text
        val pad = (6 * resources.displayMetrics.density).toInt()
        setPadding(0, pad, 0, pad)
    }

    /** Karta kanála: "názov · handle", poznámka o Bufferi, diely so stavom a prepínač "Viac možností". */
    private fun channelView(ch: Channel): View {
        val v = layoutInflater.inflate(R.layout.item_channel, container, false)
        v.findViewById<TextView>(R.id.tvChannel).text = getString(R.string.channel_title, ch.name, ch.tiktok)
        val since = Repo.formatShort(ch.since)
        if (since != null) {
            v.findViewById<TextView>(R.id.tvSince).apply {
                text = getString(R.string.channel_since, since)
                visibility = View.VISIBLE
            }
        }
        val box = v.findViewById<LinearLayout>(R.id.episodes)
        val more = v.findViewById<Button>(R.id.btnMore)
        more.visibility = View.GONE
        if (!Repo.isSupported(ch)) {
            box.addView(textLine(getString(R.string.unsupported_format) + ": " + ch.format))
            return v
        }
        when (val st = states[ch.name]) {
            null, ChannelState.Loading -> box.addView(textLine(getString(R.string.loading)))
            is ChannelState.Error -> box.addView(textLine(getString(R.string.load_error, st.message)))
            is ChannelState.Ok -> {
                if (Feeds.isSilent(st.episodes)) {
                    val day = Feeds.newestDay(st.episodes)
                    v.findViewById<TextView>(R.id.tvSilent).apply {
                        text = if (day != null) getString(R.string.channel_silent, day) else getString(R.string.channel_silent_none)
                        visibility = View.VISIBLE
                    }
                }
                if (st.episodes.isEmpty()) {
                    box.addView(textLine(getString(R.string.no_episodes)))
                } else {
                    val open = ch.name in expanded
                    val moreBoxes = ArrayList<View>()
                    st.episodes.forEachIndexed { i, ep ->
                        val ev = episodeView(ep, newest = i == 0)
                        val mb = ev.findViewById<View>(R.id.moreBox)
                        mb.visibility = if (open) View.VISIBLE else View.GONE
                        moreBoxes.add(mb)
                        box.addView(ev)
                    }
                    more.visibility = View.VISIBLE
                    more.setText(if (open) R.string.btn_less else R.string.btn_more)
                    more.setOnClickListener {
                        val nowOpen = ch.name !in expanded
                        if (nowOpen) expanded.add(ch.name) else expanded.remove(ch.name)
                        moreBoxes.forEach { it.visibility = if (nowOpen) View.VISIBLE else View.GONE }
                        more.setText(if (nowOpen) R.string.btn_less else R.string.btn_more)
                    }
                }
            }
        }
        return v
    }

    /** Jeden diel; [newest] = najnovší diel kanála (len ten sa nahráva). */
    private fun episodeView(ep: Episode, newest: Boolean): View {
        val v = layoutInflater.inflate(R.layout.item_episode, container, false)

        v.findViewById<TextView>(R.id.tvTitle).text = getString(R.string.episode_title, ep.number, ep.title)
        val due = Repo.formatDue(ep.due) ?: getString(R.string.due_unknown)
        v.findViewById<TextView>(R.id.tvMeta).text = getString(R.string.episode_due, due)

        val done = Store.isDone(this, ep.key)
        val chip = v.findViewById<TextView>(R.id.tvChip)
        when {
            done -> {
                val at = Store.doneAt(this, ep.key)
                chip.text = if (at > 0) {
                    getString(R.string.chip_done_at, SimpleDateFormat("d.M. HH:mm", Locale.ROOT).format(Date(at)))
                } else {
                    getString(R.string.chip_done)
                }
                styleChip(chip, getColor(R.color.done_green), getColor(R.color.chip_done_bg))
            }
            newest -> {
                chip.setText(R.string.chip_pending)
                styleChip(chip, getColor(R.color.chip_pending_text), getColor(R.color.chip_pending_bg))
            }
            else -> {
                chip.setText(R.string.chip_older)
                chip.setTextColor(getColor(R.color.status_gray))
                chip.setTypeface(null, android.graphics.Typeface.NORMAL)
            }
        }

        val downloaded = Downloads.savedUri(this, ep) != null
        v.findViewById<TextView>(R.id.tvStatus).setText(
            when {
                ep.key in downloading -> R.string.status_downloading
                ep.key in failed -> R.string.status_failed
                downloaded -> R.string.status_downloaded
                else -> R.string.status_not_downloaded
            }
        )

        v.findViewById<Button>(R.id.btnDownload).setOnClickListener { downloadEpisode(ep) }
        v.findViewById<Button>(R.id.btnOpen).setOnClickListener { openInTikTok(ep) }

        // Kým nie je postup naučený, ponúkne sa učenie; potom sa dá učiť znova dlhým podržaním "Nahrať automaticky".
        val hasMacro = macroSteps.isNotEmpty()
        v.findViewById<Button>(R.id.btnLearn).apply {
            visibility = if (hasMacro) View.GONE else View.VISIBLE
            setOnClickListener { learnEpisode(ep) }
        }
        v.findViewById<Button>(R.id.btnAuto).apply {
            setOnClickListener { startAuto(listOf(ep)) }
            setOnLongClickListener {
                learnEpisode(ep)
                true
            }
        }

        v.findViewById<Button>(R.id.btnDone).apply {
            setText(if (done) R.string.btn_unmark_done else R.string.btn_mark_done)
            setOnClickListener {
                Store.setDone(this@MainActivity, ep.key, !done)
                render()
            }
        }
        return v
    }

    /** Farebný štítok stavu (zaoblené pozadie). */
    private fun styleChip(chip: TextView, textColor: Int, bgColor: Int) {
        val d = resources.displayMetrics.density
        chip.setTextColor(textColor)
        chip.background = GradientDrawable().apply {
            setColor(bgColor)
            cornerRadius = 10 * d
        }
        chip.setPadding((8 * d).toInt(), (3 * d).toInt(), (8 * d).toInt(), (3 * d).toInt())
    }

    // ------------------------------------------------------------------
    // Stiahnuť + text
    // ------------------------------------------------------------------

    private fun downloadEpisode(ep: Episode) {
        withStorage {
            copyToClipboard(ep.text)
            toast(getString(R.string.toast_downloading), long = true)
            fetchInBackground(ep) { error ->
                if (error == null) {
                    val summary = Store.getLastDownload(this)
                    toast(
                        if (summary == null) getString(R.string.toast_download_done)
                        else getString(R.string.toast_download_done_info, summary),
                        long = true,
                    )
                } else {
                    toast(getString(R.string.toast_download_error, describe(error)), long = true)
                }
            }
        }
    }

    /**
     * Stiahne video do galérie na pozadí a ukazuje dialóg s priebehom (zatvorí sa pred [onDone]).
     * [onDone] sa zavolá na hlavnom vlákne (null = úspech).
     */
    private fun fetchInBackground(ep: Episode, onDone: (Exception?) -> Unit) {
        downloading.add(ep.key)
        failed.remove(ep.key)
        render()
        showDownloadDialog()
        downloader.execute {
            var lastPercent = -2 // mení sa len na vlákne sťahovania
            val error: Exception? = try {
                Downloads.fetchToGallery(this, ep) { percent ->
                    if (percent != lastPercent) {
                        lastPercent = percent
                        ui.post { if (!isDestroyed) updateDownloadDialog(percent) }
                    }
                }
                null
            } catch (e: Exception) {
                e
            }
            ui.post {
                if (isDestroyed) return@post
                dismissDownloadDialog()
                downloading.remove(ep.key)
                if (error != null) failed.add(ep.key)
                render()
                onDone(error)
            }
        }
    }

    private fun showDownloadDialog() {
        dismissDownloadDialog()
        downloadDialog = AlertDialog.Builder(this)
            .setTitle(R.string.download_dialog_title)
            .setMessage(R.string.download_dialog_wait)
            .setCancelable(false)
            .show()
    }

    private fun updateDownloadDialog(percent: Int) {
        downloadDialog?.setMessage(
            if (percent >= 0) getString(R.string.download_dialog_percent, percent) else getString(R.string.download_dialog_wait)
        )
    }

    private fun dismissDownloadDialog() {
        try {
            downloadDialog?.dismiss()
        } catch (e: Exception) {
            // okno už zaniklo spolu s aktivitou
        }
        downloadDialog = null
    }

    private fun describe(e: Exception): String =
        if (e.message.isNullOrBlank()) e.javaClass.simpleName else "${e.javaClass.simpleName}: ${e.message}"

    /** Otvorí naposledy stiahnuté video v prehrávači / galérii (overenie, že ho systém vidí). */
    private fun openLastDownload() {
        val text = Store.getLastDownloadUri(this)
        if (text == null) {
            toast(getString(R.string.toast_no_last_download))
            return
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(Uri.parse(text), "video/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            toast(getString(R.string.toast_open_gallery_failed, describe(e)), long = true)
        }
    }

    // ------------------------------------------------------------------
    // Učenie postupu
    // ------------------------------------------------------------------

    private fun learnEpisode(ep: Episode) {
        if (!isAccessibilityServiceEnabled() || TikTokAccessibilityService.instance == null) {
            toast(getString(R.string.toast_a11y_not_enabled), long = true)
            openAccessibilitySettings()
            return
        }
        if (TikTokShare.installedPackage(this) == null) {
            toast(getString(R.string.toast_tiktok_missing), long = true)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.learn_title)
            .setMessage(getString(R.string.learn_text, ep.channel.name, ep.channel.tiktok))
            .setPositiveButton(R.string.learn_start) { _, _ -> withStorage { startLearning(ep) } }
            .setNegativeButton(R.string.btn_cancel, null)
            .show()
    }

    /** Stiahne video, skopíruje popis a spustí nahrávanie klikov v TikToku. */
    private fun startLearning(ep: Episode) {
        fetchInBackground(ep) { error ->
            if (error != null) {
                toast(getString(R.string.toast_download_error, describe(error)), long = true)
            } else {
                toast(getString(R.string.toast_learn_downloaded))
                copyToClipboard(ep.text)
                val started = TikTokAccessibilityService.instance?.startRecording(ep, ep.text) == true
                toast(getString(if (started) R.string.toast_learn_started else R.string.toast_learn_failed), long = true)
            }
        }
    }

    // ------------------------------------------------------------------
    // Otvoriť v TikToku (ručné zdieľanie)
    // ------------------------------------------------------------------

    private fun openInTikTok(ep: Episode) {
        if (TikTokShare.installedPackage(this) == null) {
            toast(getString(R.string.toast_tiktok_missing), long = true)
            return
        }
        val uri = Downloads.savedUri(this, ep)
        if (uri == null) {
            toast(getString(R.string.toast_need_download))
            return
        }
        copyToClipboard(ep.text)
        toast(getString(R.string.toast_account_hint, ep.channel.tiktok), long = true)
        try {
            TikTokShare.send(this, uri, getString(R.string.chooser_title))
        } catch (e: Exception) {
            toast(getString(R.string.toast_share_failed, describe(e)), long = true)
        }
    }

    // ------------------------------------------------------------------
    // Služba dostupnosti
    // ------------------------------------------------------------------

    private fun isAccessibilityServiceEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            ?: return false
        val me = ComponentName(this, TikTokAccessibilityService::class.java)
        return enabled.split(':').any { ComponentName.unflattenFromString(it) == me }
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    // --- skrytý výpis stromu obrazovky (ladenie) ---

    private fun requestDump() {
        if (!isAccessibilityServiceEnabled()) {
            toast(getString(R.string.toast_a11y_not_enabled), long = true)
            openAccessibilitySettings()
            return
        }
        Store.requestDump(this)
        TikTokAccessibilityService.instance?.startDumpWatch()
        toast(getString(R.string.toast_dump_requested, TikTokAccessibilityService.DUMP_DELAY_MS / 1000), long = true)
    }

    private fun shareLastDump() {
        val file = Dumps.latest(this)
        if (file == null) {
            toast(getString(R.string.toast_no_dump))
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = ClipData.newRawUri("dump", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, getString(R.string.share_dump_title)))
    }

    /** Pošle najnovších (najviac 5) diag-*.json z Download/TikTokNahravac (napr. WhatsApp, Gmail). */
    private fun shareDiagnostics() {
        if (Build.VERSION.SDK_INT < 29) {
            toast(getString(R.string.toast_diag_old_android), long = true)
            return
        }
        val uris = Diag.latest(this, 5)
        if (uris.isEmpty()) {
            toast(getString(R.string.toast_no_diag))
            return
        }
        val clip = ClipData.newRawUri("diag", uris[0])
        for (u in uris.drop(1)) clip.addItem(ClipData.Item(u))
        val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "application/json"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList<Uri>(uris))
            clipData = clip
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(send, getString(R.string.share_diag_title)))
        } catch (e: Exception) {
            toast(describe(e), long = true)
        }
    }

    // ------------------------------------------------------------------
    // Povolenia a pomocné funkcie
    // ------------------------------------------------------------------

    private fun askNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFICATIONS)
        }
    }

    /** Spustí [block]; na Androide 8-9 najprv vypýta povolenie na zápis do úložiska (video ide do Movies). */
    private fun withStorage(block: () -> Unit) {
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            afterStorage = block
            requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
            return
        }
        block()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_STORAGE) {
            val action = afterStorage
            afterStorage = null
            if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                action?.invoke()
            } else {
                toast(getString(R.string.toast_storage_denied), long = true)
            }
        }
    }

    // ------------------------------------------------------------------
    // Aktualizácia appky
    // ------------------------------------------------------------------

    /**
     * Aktualizovať: zistí verziu vo vydaní `latest`; ak je iná, stiahne APK a spustí systémovú inštaláciu. Keď kontrola
     * alebo sťahovanie zlyhá, otvorí odkaz na APK v prehliadači.
     */
    private fun checkUpdate() {
        if (updateBusy) return
        updateBusy = true
        btnUpdate.isEnabled = false
        toast(getString(R.string.update_checking))
        Thread {
            var error: String? = null
            var file: java.io.File? = null
            var latest: String? = null
            try {
                val remote = Updater.fetchRemote()
                if (!Updater.isNewer(remote)) {
                    latest = remote.version
                } else {
                    ui.post { if (!isDestroyed) toast(getString(R.string.update_downloading, remote.version)) }
                    file = Updater.download(this) { percent ->
                        if (percent >= 0) ui.post { if (!isDestroyed) btnUpdate.text = getString(R.string.update_progress, percent) }
                    }
                }
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            }
            val err = error
            val apk = file
            val newest = latest
            ui.post {
                updateBusy = false
                if (isDestroyed) return@post
                btnUpdate.isEnabled = true
                btnUpdate.setText(R.string.btn_update)
                when {
                    err != null -> fallbackUpdate(err)
                    apk != null -> try {
                        Updater.install(this, apk)
                    } catch (e: Exception) {
                        fallbackUpdate(e.message ?: e.javaClass.simpleName)
                    }
                    else -> toast(getString(R.string.update_latest, newest ?: BuildConfig.VERSION_NAME), long = true)
                }
            }
        }.start()
    }

    private fun fallbackUpdate(why: String) {
        toast(getString(R.string.update_failed, why), long = true)
        try {
            Updater.openInBrowser(this)
        } catch (e: Exception) {
            // bez prehliadača ostane aspoň správa
        }
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("popis", text))
    }

    private fun toast(msg: String, long: Boolean = false) {
        Toast.makeText(this, msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
    }
}
