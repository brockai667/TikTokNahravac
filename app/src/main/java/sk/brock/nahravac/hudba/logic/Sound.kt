package sk.brock.nahravac.hudba.logic

/** Zvuk, ktorý má mať video. Hlasitosti a začiatok sú voliteľné (null = nechať, ako dá appka). */
data class SoundSpec(
    val query: String,
    val title: String,
    val titleAliases: List<String> = emptyList(),
    val artist: String,
    val artistAliases: List<String> = emptyList(),
    val startS: Double? = null,
    val addedVolume: Int? = null,
    val originalVolume: Int? = null,
    val required: Boolean = false,
    val fallback: List<SoundSpec> = emptyList(),
) {
    val titles: List<String> get() = (listOf(title) + titleAliases).map { TextNorm.norm(it) }.filter { it.isNotEmpty() }
    val artists: List<String> get() = (listOf(artist) + artistAliases).map { TextNorm.norm(it) }.filter { it.isNotEmpty() }

    /** Všetko, čo čakáme (na povolenie slov verzie, napr. keď je správny zvuk naozaj „remix“). */
    val expectedText: String get() = (listOf(title, artist) + titleAliases + artistAliases).joinToString(" ")

    val bookKey: String get() = TextNorm.norm(title) + "|" + TextNorm.norm(artist)

    /** Hlavný zvuk a najviac dve náhrady. */
    fun candidates(): List<SoundSpec> = listOf(this) + fallback.take(2)
}

/** Jeden riadok výsledkov hľadania zvuku. */
data class SoundRow(val title: String, val artist: String, val box: Box)

object RowParser {
    private val DURATION = Regex("^\\d{1,2}:\\d{2}(:\\d{2})?$")
    private val COUNT = Regex("(?i)^\\d+([.,]\\d+)?\\s*[kmb]?(\\s*(videos?|posts?|uses?|reels?|videí))?$")
    private val NOISE = setOf("use", "use sound", "use audio", "add to favorites", "add to favourites", "play", "pause", "save", "new", "trending")
    private val SEPARATOR = Regex("\\s*[·•|]\\s*")
    private val DESC_BY = Regex("^(.*)\\s+by\\s+(.*)$", RegexOption.IGNORE_CASE)

    private fun isNoise(s: String): Boolean =
        DURATION.matches(s) || COUNT.matches(s) || s.lowercase() in NOISE

    /** Časti riadku po rozdelení podľa „·“ bez dĺžok a počtov. */
    private fun parts(s: String): List<String> =
        SEPARATOR.split(s).map { it.trim() }.filter { it.isNotEmpty() && !isNoise(it) }

    /**
     * Zoskupí texty podľa klikateľného riadku: prvý text = názov, druhý = interpret. Riadok vyšší než štvrtina
     * obrazovky nie je riadok (klikateľný je celý panel) a vynechá sa - radšej „nevidím“ než hádať.
     */
    fun parse(texts: List<ScreenText>, screenH: Int): List<SoundRow> {
        val groups = texts.filter { !it.editable && it.row != null && it.row.height <= screenH / 4 }
            .groupBy { it.row!! }
        val rows = ArrayList<SoundRow>()
        for ((box, items) in groups) {
            val strings = items.sortedWith(compareBy<ScreenText>({ it.box.top }, { it.box.left }))
                .mapNotNull { it.label?.trim() }
                .filter { !isNoise(it) }
                .distinct()
            if (strings.isEmpty()) continue
            val first = parts(strings[0])
            var title = first.getOrNull(0) ?: continue
            var artist = first.getOrNull(1) ?: strings.getOrNull(1)?.let { parts(it).firstOrNull() } ?: ""
            if (artist.isEmpty()) {
                val m = DESC_BY.find(title)
                if (m != null) {
                    title = m.groupValues[1].trim()
                    artist = m.groupValues[2].trim()
                }
            }
            rows.add(SoundRow(title, artist, box))
        }
        return rows.sortedBy { it.box.top }
    }
}

object SoundMatch {
    /** Riadok sedí: názov presne, interpret obsiahnutý, žiadne neočakávané slovo verzie. Nikdy „najbližší“. */
    fun fits(row: SoundRow, spec: SoundSpec): Boolean {
        if (TextNorm.norm(row.title) !in spec.titles) return false
        val artist = TextNorm.norm(row.artist)
        if (spec.artists.none { TextNorm.containsWords(artist, it) }) return false
        return TextNorm.extraVersionWords(row.title + " " + row.artist, spec.expectedText).isEmpty()
    }

    /** Najvyšší zo sediacich riadkov, alebo null. */
    fun match(rows: List<SoundRow>, spec: SoundSpec): SoundRow? = rows.filter { fits(it, spec) }.minByOrNull { it.box.top }
}
