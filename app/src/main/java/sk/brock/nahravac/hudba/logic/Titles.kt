package sk.brock.nahravac.hudba.logic

object Titles {
    private const val MAX = 100
    private val SPACES = Regex("\\s+")

    /** Názov pre YouTube: jedna medzera medzi slovami, „ #shorts“ ak sa zmestí, najviac 100 znakov. */
    fun youtube(title: String): String {
        var t = SPACES.replace(title, " ").trim()
        if (t.isEmpty()) return ""
        if (!t.contains("#shorts", ignoreCase = true) && t.length + 8 <= MAX) t += " #shorts"
        t = t.take(MAX)
        if (t.isNotEmpty() && t.last().isHighSurrogate()) t = t.dropLast(1)
        return t.trim()
    }

    /** Sedí popis na obrazovke s tým, čo sme vpísali? Porovnáva prvých [prefix] znakov bez rozdielov v medzerách. */
    fun captionShown(screen: String?, caption: String, prefix: Int = 25): Boolean {
        if (screen == null) return false
        val want = SPACES.replace(caption, " ").trim().take(prefix).trim()
        return want.isNotEmpty() && SPACES.replace(screen, " ").contains(want)
    }
}
