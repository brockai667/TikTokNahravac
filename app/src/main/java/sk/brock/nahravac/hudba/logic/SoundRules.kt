package sk.brock.nahravac.hudba.logic

/** Ako dopadol krok so zvukom v editore. */
enum class SoundOutcome {
    /** Čakaný zvuk je pripojený a prečítaný. */
    VERIFIED,
    /** Nechceme zvuk a naozaj tam žiadny nie je. */
    NONE,
    /** Ani hlavný zvuk, ani náhrady sa v hľadaní nenašli. */
    MISSING,
    /** Chyba appky: hľadanie sa neotvorilo, neznáma obrazovka. */
    UI_ERROR,
    /** Cudzí zvuk, ktorý sa nedá odstrániť. */
    OTHER_STUCK,
    /** Štítok sa nedá prečítať. */
    UNREADABLE,
}

enum class NextAction {
    /** Zvuk je v poriadku, pokračovať na popis. */
    CONTINUE,
    /** Zahodiť koncept a ísť znova s videom „full“ bez zvuku z knižnice. */
    USE_FULL,
    /** Zahodiť koncept, skúsiť v ďalšom okne. */
    RETRY_LATER,
    /** Zvuk je povinný a chýba: neposielať. */
    SKIP_NO_SOUND,
    /** Nikdy neposlať: snímka obrazovky a koniec. */
    BLOCK,
}

object SoundRules {
    /** Koľkokrát smie chyba appky odložiť video na ďalšie okno, kým sa použije „full“. */
    const val MAX_UI_RETRIES = 2

    /** Po koľkých nenájdeniach za sebou sa pesnička považuje za mŕtvu. */
    const val DEAD_AFTER = 3

    /** [uiTries] = koľko chýb appky pri tomto videu už bolo pred touto. */
    fun next(outcome: SoundOutcome, required: Boolean, uiTries: Int): NextAction = when (outcome) {
        SoundOutcome.VERIFIED, SoundOutcome.NONE -> NextAction.CONTINUE
        SoundOutcome.MISSING -> if (required) NextAction.SKIP_NO_SOUND else NextAction.USE_FULL
        SoundOutcome.UI_ERROR -> when {
            uiTries < MAX_UI_RETRIES -> NextAction.RETRY_LATER
            required -> NextAction.SKIP_NO_SOUND
            else -> NextAction.USE_FULL
        }
        SoundOutcome.OTHER_STUCK, SoundOutcome.UNREADABLE -> NextAction.BLOCK
    }

    /** Zvuky, ktoré sa ešte oplatí hľadať (mŕtve sa vynechajú). */
    fun usable(spec: SoundSpec, misses: (String) -> Int): List<SoundSpec> =
        spec.candidates().filter { misses(it.bookKey) < DEAD_AFTER }
}
