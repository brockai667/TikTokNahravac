package sk.brock.nahravac

import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent

/**
 * Ticho počas nahrávania (od 0.6.5): médiá (TikTok prehráva videá nahlas), notifikácie a systémové zvuky (zámok,
 * klávesnica PINu) idú na nulu ešte pred prvým krokom a vrátia sa až po poslednom. Budíka (STREAM_ALARM) sa appka
 * nikdy nedotkne a zvonenie hovorov nestišuje. Pôvodné hlasitosti sú aj na disku ([Store]), takže sa vrátia aj po
 * páde procesu ([restoreIfPending]).
 */
object Silence {
    private const val MUSIC = AudioManager.STREAM_MUSIC
    private val STREAMS = intArrayOf(MUSIC, AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM)

    /** Strážca: takto často sa kontroluje, či médiá niečo nezosilnilo (napr. odpojené slúchadlá). */
    private const val CHECK_MS = 1_000L

    /** Po príkaze „pauza“ sa čaká najviac toľko, kým prehrávanie skončí. */
    private const val PAUSE_WAIT_MS = 5_000L

    /** Koľko behov práve chce ticho (nočný a ručný sa môžu na chvíľu prekryť). */
    private var users = 0
    private var guard: Thread? = null

    /** Pred stíšením už niečo hralo (napr. hudba používateľa) - na konci sa nepauzuje. */
    private var wasPlaying = false

    /** Do výsledku noci: koľkokrát sa médiá stíšili znova, či sa to vôbec podarilo a či na konci ešte niečo hralo. */
    private var raised = 0
    private var stuck = false
    private var leftMuted = false

    private fun audio(app: Context): AudioManager = app.getSystemService(AudioManager::class.java)

    /** Stíši telefón. Každé volanie potrebuje jedno [stop]. Nikdy nehádže - kvôli zvuku nesmie vypadnúť nahrávanie. */
    @Synchronized
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        users++
        if (users > 1) return
        raised = 0
        stuck = false
        leftMuted = false
        wasPlaying = false
        try {
            mute(app, audio(app))
        } catch (e: Exception) {
            stuck = true
        }
        guard = Thread {
            try {
                while (true) {
                    Thread.sleep(CHECK_MS)
                    check(app)
                }
            } catch (e: InterruptedException) {
                // koniec ticha
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun mute(app: Context, am: AudioManager) {
        wasPlaying = am.isMusicActive
        // Najprv zapísať všetky hodnoty (na niektorých telefónoch sú notifikácie, systém a zvonenie jedna hlasitosť).
        // Nula s nezmazaným záznamom = zvyšok po spadnutom behu, vtedy platí starý záznam.
        for (st in STREAMS) {
            val now = volume(am, st)
            if (now > 0 || Store.savedVolume(app, st) < 0) Store.setSavedVolume(app, st, now)
        }
        val ringer = am.ringerMode
        for (st in STREAMS) if (volume(am, st) > 0) setVolume(am, st, 0)
        // Tam, kde je to jedna hlasitosť, nula prepne telefón na vibrovanie - na konci sa vráti späť.
        if (am.ringerMode != ringer) Store.setSavedRinger(app, ringer)
        stuck = volume(am, MUSIC) > 0
    }

    /**
     * Koniec ticha, hlasitosti sa vrátia. [pauseFirst] (nočný beh): keby ešte niečo hralo (napr. TikTok na pozadí),
     * najprv dostane „pauza“; ak hrá aj potom, médiá ostanú na nule, kým sa appka znova neotvorí - radšej ticho než
     * zobudiť majiteľa. Volať mimo hlavného vlákna.
     */
    fun stop(ctx: Context, pauseFirst: Boolean = false) {
        val app = ctx.applicationContext
        val am = audio(app)
        val playing = pauseFirst && try {
            !pausePlayback(am)
        } catch (e: Exception) {
            false
        }
        synchronized(this) {
            if (users == 0) return
            users--
            if (users > 0) return
            guard?.interrupt()
            guard = null
            leftMuted = playing
            restore(app, am, keepMusicMuted = playing)
        }
    }

    /** Po páde procesu počas ticha (otvorenie appky, štart telefónu, ďalší nočný beh): vráti hlasitosti, ak nič nebeží. */
    @Synchronized
    fun restoreIfPending(ctx: Context) {
        if (users > 0) return
        val app = ctx.applicationContext
        restore(app, audio(app), keepMusicMuted = false)
    }

    /** Krátky popis do výsledku noci. */
    @Synchronized
    fun note(): String = when {
        stuck -> "⚠ zvuk sa nepodarilo vypnúť"
        leftMuted -> "zvuk vypnutý, na konci ešte niečo hralo (hlasitosť médií ostala na nule)"
        raised > 0 -> "zvuk vypnutý ($raised× znova stíšený)"
        else -> "zvuk vypnutý"
    }

    /** Strážca: médiá musia ostať na nule celý čas. */
    @Synchronized
    private fun check(app: Context) {
        if (users == 0) return
        val am = audio(app)
        if (volume(am, MUSIC) <= 0) return
        setVolume(am, MUSIC, 0)
        if (volume(am, MUSIC) > 0) stuck = true else raised++
    }

    private fun restore(app: Context, am: AudioManager, keepMusicMuted: Boolean) {
        for (st in STREAMS) {
            if (st == MUSIC && keepMusicMuted) continue
            val v = Store.savedVolume(app, st)
            if (v < 0) continue
            // Hlasitosť, ktorú medzitým zvýšil používateľ, ostáva jeho. Keď systém zmenu potichu odmietne, záznam ostáva
            // a skúsi sa to nabudúce.
            val back = v == 0 || volume(am, st) > 0 || (setVolume(am, st, v) && volume(am, st) > 0)
            if (back) Store.setSavedVolume(app, st, -1)
        }
        val ringer = Store.savedRinger(app)
        if (ringer >= 0) {
            try {
                if (am.ringerMode != ringer) am.ringerMode = ringer
            } catch (e: Exception) {
                // režim Nerušiť zmenu nedovolil
            }
            Store.setSavedRinger(app, -1)
        }
    }

    /** Hrá ešte niečo? Pošle „pauza“ a chvíľu počká. False = stále hrá. */
    private fun pausePlayback(am: AudioManager): Boolean {
        if (wasPlaying || !am.isMusicActive) return true
        try {
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE))
            am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE))
        } catch (e: Exception) {
        }
        val end = SystemClock.uptimeMillis() + PAUSE_WAIT_MS
        while (am.isMusicActive) {
            if (SystemClock.uptimeMillis() >= end) return false
            try {
                Thread.sleep(200)
            } catch (e: InterruptedException) {
                return false
            }
        }
        return true
    }

    private fun volume(am: AudioManager, stream: Int): Int = try {
        am.getStreamVolume(stream)
    } catch (e: Exception) {
        0
    }

    /** False = systém zmenu nedovolil (napr. režim Nerušiť bez povolenia). */
    private fun setVolume(am: AudioManager, stream: Int, v: Int): Boolean = try {
        am.setStreamVolume(stream, v, 0)
        true
    } catch (e: Exception) {
        false
    }
}
