package sk.brock.nahravac.hudba.logic

/** Obdĺžnik na obrazovke v px. */
data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
}

/** Jeden prvok obrazovky tak, ako ho vidí služba dostupnosti (bez závislosti od Androidu, aby sa dal testovať). */
data class ScreenText(
    val text: String?,
    val desc: String?,
    val id: String?,
    val box: Box,
    /** Hranice najbližšieho klikateľného predka (alebo seba) = „riadok“ v zozname; null = nič klikateľné. */
    val row: Box? = null,
    val editable: Boolean = false,
) {
    /** Text, inak popis. */
    val label: String? get() = text?.takeIf { it.isNotBlank() } ?: desc?.takeIf { it.isNotBlank() }
}
