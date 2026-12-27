package sk.brock.nahravac.hudba.logic

import java.util.Locale

/**
 * Rozpoznanie našich účtov podľa textov na obrazovke. Kľúč = malé písmená a číslice;
 * kľúče kratšie než 5 znakov sa ignorujú. „@min.dblowndaily“ -> „mindblowndaily“.
 */
object Accounts {
    private const val MIN_LEN = 5
    private val GAPS = Regex("[\\s,·•|]+")

    fun norm(s: String): String = s.lowercase(Locale.ROOT).filter { it in 'a'..'z' || it in '0'..'9' }

    fun keys(handle: String): List<String> = listOf(norm(handle.removePrefix("@"))).filter { it.length >= MIN_LEN }

    /** Text patrí účtu: obsahuje kľúč, alebo je (orezaným) začiatkom kľúča. */
    fun matches(label: String?, keys: List<String>): Boolean {
        if (label == null || keys.isEmpty()) return false
        val n = norm(label)
        if (n.length < MIN_LEN) return false
        return keys.any { n.contains(it) || it.startsWith(n) }
    }

    /** Celý text je presne náš účet („@min.dblowndaily“). Len toto platí ako dôkaz, že účet je prepnutý. */
    fun exact(label: String?, keys: List<String>): Boolean = label != null && norm(label) in keys

    /** Riadok v zozname účtov: účet je celý text alebo jedno jeho slovo; „curiodaily2“ pre „curiodaily“ nie. */
    fun row(label: String?, keys: List<String>): Boolean =
        label != null && (exact(label, keys) || label.split(GAPS).any { norm(it) in keys })

    /** Riadok s orezaným menom („mindblowndai…“): začiatok kľúča, aspoň 5 znakov. */
    fun cutRow(label: String?, keys: List<String>): Boolean {
        if (label == null || !TextNorm.isTruncated(label)) return false
        val n = norm(label)
        return n.length >= MIN_LEN && keys.any { it.startsWith(n) }
    }
}
