package sk.brock.nahravac.hudba.logic

import kotlin.math.abs
import kotlin.math.roundToInt

/** Posuvník hlasitosti: hranice, rozsah z prístupnosti a vlastný popis. */
data class Slider(val box: Box, val desc: String?, val min: Float, val max: Float, val current: Float)

object Volume {
    private val PERCENT = Regex("(\\d{1,3})\\s*(%|percent)", RegexOption.IGNORE_CASE)
    private val BARE = Regex("^\\d{1,3}$")

    /** Číslo hlasitosti z textu „50%“, „Original sound, 50 percent“ alebo „50“. */
    fun parsePercent(s: String?): Int? {
        val t = s?.trim() ?: return null
        PERCENT.find(t)?.let { return it.groupValues[1].toInt() }
        return if (BARE.matches(t)) t.toInt() else null
    }

    /** Hodnota posuvníka pre želanú hlasitosť: rozsah 0..1 = zlomok, rozsah od 0 do 100 a viac = priamo číslo. */
    fun progressFor(wanted: Int, min: Float, max: Float): Float {
        val v = when {
            max <= 1.0001f -> wanted / 100f
            min == 0f && max >= 100f -> wanted.toFloat()
            else -> min + (max - min) * wanted / 100f
        }
        return v.coerceIn(min, max)
    }

    /** Aktuálna hlasitosť posuvníka v tých istých jednotkách ako [progressFor]. */
    fun read(s: Slider): Int? {
        if (s.max <= s.min) return null
        return when {
            s.max <= 1.0001f -> (s.current * 100f).roundToInt()
            s.min == 0f && s.max >= 100f -> s.current.roundToInt()
            else -> ((s.current - s.min) * 100f / (s.max - s.min)).roundToInt()
        }
    }

    fun close(actual: Int?, wanted: Int, tolerance: Int = 3): Boolean = actual != null && abs(actual - wanted) <= tolerance

    /**
     * Index posuvníka, ku ktorému patrí niektorý štítok z [wanted]: vlastný popis, inak najbližší štítok nad ním
     * alebo v jeho riadku. [all] = štítky všetkých posuvníkov, aby cudzí bližší štítok vyhral. null = nevieme.
     */
    fun pick(sliders: List<Slider>, texts: List<ScreenText>, wanted: List<String>, all: List<String>): Int? {
        fun named(s: String?, names: List<String>): Boolean =
            s != null && names.any { TextNorm.containsWords(TextNorm.plain(s), TextNorm.plain(it)) }

        sliders.forEachIndexed { i, s -> if (named(s.desc, wanted)) return i }
        val labels = texts.filter { named(it.label, all + wanted) }
        sliders.forEachIndexed { i, s ->
            val own = labels
                .filter { it.box.centerY <= s.box.bottom }
                .minByOrNull { abs(s.box.centerY - it.box.centerY) }
            if (own != null && named(own.label, wanted)) return i
        }
        return null
    }
}
