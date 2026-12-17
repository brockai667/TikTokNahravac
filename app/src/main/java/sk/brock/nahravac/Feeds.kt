package sk.brock.nahravac

import android.content.Context
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Spoločný výber pre veľké tlačidlo aj nočný beh: načítanie feedov (každý kanál zvlášť, pri chybe ešte 2×),
 * najnovší nenahratý diel každého kanála a „tichá fabrika“ (nový diel neprišiel dlhšie než [SILENT_DAYS] dni).
 */
object Feeds {
    /** Koľko dielov kanála sa načíta (zobrazujú sa všetky, nahráva sa len najnovší). */
    const val EPISODES_PER_CHANNEL = 3

    /** Koľkokrát sa zlyhaný feed skúsi znova. */
    const val RETRIES = 2

    /** Fabrika bez nového dielu dlhšie než toľko dní = „mlčí“ (nie je to chyba nahrávania). */
    const val SILENT_DAYS = 3L

    /** Diely kanála; pri chybe skúsi ešte [retries]× (pauza 3 s, 6 s). Výnimka = kanál sa nenačítal. Mimo hlavného vlákna. */
    fun fetch(ch: Channel, retries: Int = RETRIES): List<Episode> {
        var attempt = 0
        while (true) {
            try {
                return Repo.fetchEpisodes(ch, EPISODES_PER_CHANNEL)
            } catch (e: Exception) {
                if (attempt >= retries) throw e
                attempt++
                Thread.sleep(attempt * 3_000L)
            }
        }
    }

    /**
     * Pre každý kanál (v poradí z channels.json) najnovší diel, ktorý ešte nie je označený ako hotový.
     * [episodesOf] = načítané diely kanála, null = nenačítaný (chyba alebo ešte beží).
     */
    fun newestNotDone(ctx: Context, channels: List<Channel>, episodesOf: (Channel) -> List<Episode>?): List<Episode> {
        val items = ArrayList<Episode>()
        for (ch in channels) {
            val newest = episodesOf(ch)?.firstOrNull() ?: continue
            if (!Store.isDone(ctx, newest.key)) items.add(newest)
        }
        return items
    }

    /** Čas najnovšieho dielu (podľa termínu/vytvorenia), null = žiadny diel s dátumom. */
    fun newestAt(episodes: List<Episode>): Instant? = episodes.mapNotNull { Repo.instantOf(it.due) }.maxOrNull()

    /**
     * Fabrika mlčí: žiadny diel, alebo najnovší je starší než [SILENT_DAYS] dni. Diely bez dátumu sa nedajú posúdiť
     * (false).
     */
    fun isSilent(episodes: List<Episode>, now: Instant = Instant.now()): Boolean {
        if (episodes.isEmpty()) return true
        val at = newestAt(episodes) ?: return false
        return Duration.between(at, now) > Duration.ofDays(SILENT_DAYS)
    }

    private val dayFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("d. M.")

    /** „d. M.“ najnovšieho dielu v čase telefónu, null = bez dátumu. */
    fun newestDay(episodes: List<Episode>): String? =
        newestAt(episodes)?.atZone(ZoneId.systemDefault())?.format(dayFormat)

    /** „Fabrika mlčí: X (od 10. 12.), Y (žiadny diel)“ pre súhrn a notifikáciu. */
    fun silentText(silent: List<Pair<Channel, List<Episode>>>): String =
        silent.joinToString(", ") { (ch, eps) ->
            val day = newestDay(eps)
            if (day != null) "${ch.name} (od $day)" else "${ch.name} (žiadny diel)"
        }

    /** Predložka pred číslom: „zo“ pred číslami, ktoré sa vyslovujú na s/š/z/ž (4, 6, 7, 14, 16, 17, 40…), inak „z“. */
    fun zZo(n: Int): String {
        val zo = n == 4 || n == 6 || n == 7 || n == 14 || n == 16 || n == 17 ||
            n in 40..49 || n in 60..79 || n in 100..199
        return if (zo) "zo" else "z"
    }
}
