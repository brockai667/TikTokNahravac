package sk.brock.nahravac.hudba.logic

import java.text.Normalizer
import java.util.Locale

/** Porovnávanie textov z obrazovky: malé písmená, bez diakritiky a interpunkcie, bez „(feat. …)“. */
object TextNorm {
    private val MARKS = Regex("\\p{Mn}+")
    private val FEAT_BRACKET = Regex("[(\\[]\\s*(feat|ft|featuring)\\b[^)\\]]*[)\\]]")
    private val FEAT_TAIL = Regex("\\s(feat\\.|ft\\.|featuring\\s).*$")
    private val OTHER = Regex("[^\\p{L}\\p{N}]+")

    /** Slová, ktoré robia z pesničky inú verziu; riadok s nimi sa neberie, ak ich nečakáme. */
    val VERSION_PHRASES = listOf(
        "sped up", "speed up", "slowed", "remix", "reverb", "cover", "live", "instrumental",
        "karaoke", "nightcore", "8d", "mashup",
    )

    /** Len malé písmená, bez diakritiky a interpunkcie; „feat.“ ostáva. */
    fun plain(s: String): String {
        val lower = s.lowercase(Locale.ROOT)
        val noMarks = MARKS.replace(Normalizer.normalize(lower, Normalizer.Form.NFD), "")
        return OTHER.replace(noMarks, " ").trim()
    }

    /** Ako [plain], navyše odstráni „feat.“ časť. */
    fun norm(s: String): String {
        val lower = s.lowercase(Locale.ROOT)
        val noFeat = FEAT_TAIL.replace(FEAT_BRACKET.replace(lower, " "), " ")
        return plain(noFeat)
    }

    /** Sú slová [phrase] v [text] ako celé slová? Obe musia byť už normalizované. */
    fun containsWords(text: String, phrase: String): Boolean =
        phrase.isNotEmpty() && " $text ".contains(" $phrase ")

    /** Slová verzie, ktoré sú v [seen] a nie sú v [expected]. */
    fun extraVersionWords(seen: String, expected: String): List<String> {
        val a = plain(seen)
        val b = plain(expected)
        return VERSION_PHRASES.filter { containsWords(a, it) && !containsWords(b, it) }
    }

    fun isTruncated(s: String): Boolean = s.trimEnd().let { it.endsWith("…") || it.endsWith("...") }
}
