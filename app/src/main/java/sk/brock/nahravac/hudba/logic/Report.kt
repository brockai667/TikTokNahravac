package sk.brock.nahravac.hudba.logic

/** Riadok do posted.jsonl. Skladá sa ručne, aby poradie kľúčov bolo stále rovnaké. */
data class Report(
    val id: String,
    val net: String,
    val at: String,
    val dry: Boolean,
    /** posted, sent_unverified, dry_ok, skipped_no_sound, skipped_busy, retry_later, failed */
    val result: String,
    val variant: String,
    val soundExpected: String,
    val soundSeen: String,
    /** verified, none, missing, ui_error, other, unreadable, not_checked */
    val soundResult: String,
    val afterPost: String,
    val reason: String,
    val app: String,
    val tookS: Long,
) {
    fun line(): String = "{" + listOf(
        "id" to q(id), "net" to q(net), "at" to q(at), "dry" to dry.toString(), "result" to q(result),
        "variant" to q(variant), "sound_expected" to q(soundExpected), "sound_seen" to q(soundSeen),
        "sound_result" to q(soundResult), "after_post" to q(afterPost), "reason" to q(reason), "app" to q(app),
        "took_s" to tookS.toString(),
    ).joinToString(",") { "\"" + it.first + "\":" + it.second } + "}\n"

    private fun q(s: String): String {
        val b = StringBuilder("\"")
        for (c in s) {
            when {
                c == '"' -> b.append("\\\"")
                c == '\\' -> b.append("\\\\")
                c == '\n' -> b.append("\\n")
                c < ' ' -> b.append(' ')
                else -> b.append(c)
            }
        }
        return b.append('"').toString()
    }
}
