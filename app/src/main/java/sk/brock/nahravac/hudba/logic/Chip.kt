package sk.brock.nahravac.hudba.logic

/** Čo je v editore pripojené: nič, čakaný zvuk, iný zvuk, alebo sa to nedá prečítať. */
enum class SoundState { NONE, VERIFIED, OTHER, UNREADABLE }

/** Čítanie štítku zvuku v editore (TikTok: „Add sound“ hore v strede, id tv_top_text). */
object Chip {
    private const val MIN_CUT = 12

    /**
     * Nájde štítok zvuku: podľa id, inak podľa textu „nič“ v hornej štvrtine, inak text vpravo od ikony „Music“.
     * null = na obrazovke ho nevidno.
     */
    fun find(texts: List<ScreenText>, screenH: Int, idSuffix: String?, noneLabels: List<String>): ScreenText? {
        val top = texts.filter { it.box.top < screenH / 4 }
        if (idSuffix != null) {
            top.firstOrNull { it.id?.endsWith(idSuffix) == true && it.label != null }?.let { return it }
        }
        top.firstOrNull { t -> t.label != null && noneLabels.any { it.equals(t.label!!.trim(), ignoreCase = true) } }
            ?.let { return it }
        val icon = top.firstOrNull { it.desc?.equals("Music", ignoreCase = true) == true } ?: return null
        return top.firstOrNull { t ->
            t.text?.isNotBlank() == true && t.box.left >= icon.box.right - 10 &&
                t.box.top <= icon.box.centerY && t.box.bottom >= icon.box.centerY
        }
    }

    /**
     * Zaradí text štítku. Orezaný text („…“) sedí len pri aspoň [MIN_CUT] zhodných znakoch začiatku
     * alebo keď je celý názov a za ním začiatok interpreta. Bez [expected] je každý iný text než „nič“ cudzí zvuk.
     */
    fun classify(chip: String?, expected: SoundSpec?, noneLabels: List<String>): SoundState {
        val raw = chip?.trim()
        if (raw.isNullOrEmpty()) return SoundState.UNREADABLE
        if (noneLabels.any { it.equals(raw, ignoreCase = true) }) return SoundState.NONE
        if (expected == null) return SoundState.OTHER
        if (TextNorm.extraVersionWords(raw, expected.expectedText).isNotEmpty()) return SoundState.OTHER
        val cut = TextNorm.isTruncated(raw)
        val n = TextNorm.norm(raw)
        if (n.isEmpty()) return SoundState.UNREADABLE
        for (title in expected.titles) {
            if (n == title) return SoundState.VERIFIED
            if (n.startsWith("$title ")) {
                val rest = n.removePrefix("$title ").removePrefix("by ")
                val ok = expected.artists.any { a -> rest == a || rest.startsWith("$a ") || (cut && a.startsWith(rest)) }
                if (ok) return SoundState.VERIFIED
            }
            if (cut && n.length >= MIN_CUT && title.startsWith(n)) return SoundState.VERIFIED
        }
        return SoundState.OTHER
    }
}
