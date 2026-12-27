package sk.brock.nahravac.hudba.logic

/**
 * Texty, ktoré sa hľadajú na obrazovke. Overený je len „Add sound“ (TikTok editor, mobil A14, 24. 12. 2026);
 * ostatné sú odhad a treba ich doplniť po prvom sedení pri mobile (dajú sa prepísať z feedu kľúčom „labels“).
 */
data class SoundLabels(
    /** Tlačidlo/štítok, ktorý otvorí výber zvuku. */
    val open: List<String>,
    /** Text štítku, keď nie je pripojený žiadny zvuk. */
    val none: List<String>,
    /** Ťuk, ktorý v paneli otvorí hľadanie. */
    val search: List<String>,
    /** Potvrdenie vybraného zvuku. */
    val use: List<String>,
    /** Odstránenie zvuku. */
    val remove: List<String>,
    /** Otvorenie nastavenia hlasitosti. */
    val volume: List<String>,
    val addedSlider: List<String>,
    val originalSlider: List<String>,
)

object Labels {
    val TIKTOK = SoundLabels(
        open = listOf("Add sound"),
        none = listOf("Add sound"),
        search = listOf("Search", "Search sounds", "Search music"),
        use = listOf("Use", "Use sound", "Use this sound", "Done"),
        remove = listOf("Remove", "Remove sound"),
        volume = listOf("Volume"),
        addedSlider = listOf("Added sound"),
        originalSlider = listOf("Original sound"),
    )
    val INSTAGRAM = SoundLabels(
        open = listOf("Audio", "Add audio", "Music", "Add music"),
        none = listOf("Audio", "Add audio", "Add music"),
        search = listOf("Search music", "Search", "Search audio"),
        use = listOf("Done", "Use audio"),
        remove = listOf("Remove", "Remove audio"),
        volume = listOf("Volume", "Controls"),
        addedSlider = listOf("Music", "Audio", "Added audio"),
        originalSlider = listOf("Camera audio", "Original audio"),
    )
    val YOUTUBE = SoundLabels(
        open = listOf("Add sound", "Sound"),
        none = listOf("Add sound", "Sound"),
        search = listOf("Search", "Search music", "Search sounds"),
        use = listOf("Add", "Use this sound", "Done"),
        remove = listOf("Remove sound", "Remove"),
        volume = listOf("Volume"),
        addedSlider = listOf("Music", "Added sound"),
        originalSlider = listOf("Video", "Original audio", "Your audio"),
    )

    /** Konečné tlačidlá: ťuká na ne len finalTap, nikdy krok so zvukom. */
    val FINAL = listOf(
        "Post", "Post Now", "Post anyway", "Share", "Share now", "Upload", "Upload Short", "Publish",
        "Uverejniť", "Uverejnit", "Zverejniť", "Publikovať", "Zdieľať", "Nahrať",
        "Uverejniť teraz", "Zverejniť teraz", "Publikovať teraz",
    )

    /** Na toto appka nikdy neťukne. */
    val NEVER = listOf(
        "Your Story", "Add to your story", "Add to story", "Tvoj príbeh", "Váš príbeh", "Delete", "Save draft",
        // propagácia a platby
        "Boost", "Boost Post", "Boost Reel", "Boost Short", "Promote", "Promote post", "Propagovať",
        "Buy", "Buy now", "Purchase", "Pay", "Pay now", "Order now", "Checkout", "Subscribe", "Recharge", "Get coins",
        "Try Premium", "Get Premium", "Kúpiť", "Zaplatiť", "Objednať",
        // povolenia a nastavenia
        "Allow", "Allow all", "Allow access", "Always allow", "While using the app", "Only this time",
        "Povoliť", "Pri používaní aplikácie", "Iba tentoraz", "Go LIVE",
    )

    /** Časti dlhších textov, na ktoré sa tiež nikdy neťuká (napr. „Your video deserves more views… Spend €1.“). */
    private val NEVER_PART = listOf("your story", "free trial", "spend €", "spend \$", "boost post", "promote this")

    fun forbidden(label: String): Boolean {
        val l = label.trim()
        return NEVER.any { it.equals(l, ignoreCase = true) } || NEVER_PART.any { l.contains(it, ignoreCase = true) }
    }

    /** Štítok, ktorý smie krok so zvukom hľadať a ťuknúť. */
    fun safe(label: String): Boolean =
        label.isNotBlank() && !forbidden(label) && FINAL.none { it.equals(label.trim(), ignoreCase = true) }

    /**
     * Prepíše zoznamy z feedu ([over]: meno zoznamu -> texty). Vzdialené štítky smú meniť len hľadané texty:
     * konečné a zakázané sa zahodia; prázdny výsledok = platí pôvodný zoznam.
     */
    fun merge(base: SoundLabels, over: Map<String, List<String>>): SoundLabels {
        fun pick(key: String, old: List<String>): List<String> {
            val new = over[key]?.map { it.trim() }?.filter { safe(it) }.orEmpty()
            return if (new.isEmpty()) old else new
        }
        return SoundLabels(
            open = pick("open", base.open),
            none = pick("none", base.none),
            search = pick("search", base.search),
            use = pick("use", base.use),
            remove = pick("remove", base.remove),
            volume = pick("volume", base.volume),
            addedSlider = pick("added_slider", base.addedSlider),
            originalSlider = pick("original_slider", base.originalSlider),
        )
    }
}
