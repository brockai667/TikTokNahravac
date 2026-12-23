package sk.brock.nahravac

import android.content.Context
import android.content.SharedPreferences
import java.io.File

/** Malé úložisko v SharedPreferences: hotovo, Uri stiahnutého videa, potvrdenie pred uverejnením, požiadavka na výpis stromu. */
object Store {
    private fun prefs(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences("nahravac", Context.MODE_PRIVATE)

    fun isDone(ctx: Context, key: String): Boolean = prefs(ctx).getBoolean("done_$key", false)

    /** Označí diel ako nahratý (aj s časom, pozri [doneAt]) alebo označenie zruší. */
    fun setDone(ctx: Context, key: String, done: Boolean) {
        prefs(ctx).edit().apply {
            putBoolean("done_$key", done)
            if (done) putLong("done_at_$key", System.currentTimeMillis()) else remove("done_at_$key")
        }.apply()
    }

    /** Čas (ms), kedy bol diel označený ako nahratý; 0 = neznámy (staršia verzia) alebo nenahratý. */
    fun doneAt(ctx: Context, key: String): Long = prefs(ctx).getLong("done_at_$key", 0L)

    /** Uri videa, ktoré appka sama uložila do galérie (text), alebo null. */
    fun getVideoUri(ctx: Context, key: String): String? = prefs(ctx).getString("uri_$key", null)

    fun setVideoUri(ctx: Context, key: String, uri: String) {
        prefs(ctx).edit().putString("uri_$key", uri).apply()
    }

    /** Uri obalu, ktorý appka uložila do galérie spolu s videom (text), alebo null. */
    fun getCoverUri(ctx: Context, key: String): String? = prefs(ctx).getString("cover_$key", null)

    /** Zapamätá Uri obalu; null = epizóda nemá obal (starý záznam sa zmaže). */
    fun setCoverUri(ctx: Context, key: String, uri: String?) {
        prefs(ctx).edit().apply {
            if (uri == null) remove("cover_$key") else putString("cover_$key", uri)
        }.apply()
    }

    /** Jednoriadkový popis posledného úspešného stiahnutia (názov, veľkosť, priečinok, dĺžka), alebo null. */
    fun getLastDownload(ctx: Context): String? = prefs(ctx).getString("last_download", null)

    /** Uri posledného úspešne stiahnutého videa (text), alebo null. */
    fun getLastDownloadUri(ctx: Context): String? = prefs(ctx).getString("last_download_uri", null)

    /** Čas (ms) posledného úspešného stiahnutia; 0 = žiadne. */
    fun getLastDownloadAt(ctx: Context): Long = prefs(ctx).getLong("last_download_at", 0L)

    fun setLastDownload(ctx: Context, summary: String, uri: String) {
        prefs(ctx).edit()
            .putString("last_download", summary)
            .putString("last_download_uri", uri)
            .putLong("last_download_at", System.currentTimeMillis())
            .apply()
    }

    /** Samočinné nahrávanie každých 5 min (predvolene zapnuté). */
    fun isAutoRun(ctx: Context): Boolean = prefs(ctx).getBoolean("auto_run", true)

    fun setAutoRun(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("auto_run", on).apply()
    }

    /** Koľkokrát už samočinný režim spustil diel [key] (ručné spustenia sa nepočítajú). */
    fun autoTries(ctx: Context, key: String): Int = prefs(ctx).getInt("auto_tries_$key", 0)

    fun addAutoTry(ctx: Context, key: String) {
        prefs(ctx).edit()
            .putInt("auto_tries_$key", autoTries(ctx, key) + 1)
            .putLong("auto_try_at_$key", System.currentTimeMillis())
            .apply()
    }

    /** Čas (ms) posledného samočinného pokusu; 0 = žiadny alebo zo staršej verzie. */
    fun autoTryAt(ctx: Context, key: String): Long = prefs(ctx).getLong("auto_try_at_$key", 0L)

    /** Odoslanie Instagram/YouTube príspevku do kampane: hotovo a počet pokusov (pozri [AutoRun.dueSubmits]). */
    fun isSubmitDone(ctx: Context, id: String): Boolean = prefs(ctx).getBoolean("submit_done_$id", false)

    fun setSubmitDone(ctx: Context, id: String) {
        prefs(ctx).edit().putBoolean("submit_done_$id", true).apply()
    }

    fun submitTries(ctx: Context, id: String): Int = prefs(ctx).getInt("submit_tries_$id", 0)

    fun setSubmitTries(ctx: Context, id: String, n: Int) {
        prefs(ctx).edit().putInt("submit_tries_$id", n).apply()
    }

    /** Dôvod „kampaň neberie klipy“ je už pre odkaz [id] zapísaný (píše sa len raz, pozri [AutoRun.noteClosed]). */
    fun isSubmitClosed(ctx: Context, id: String): Boolean = prefs(ctx).getBoolean("submit_closed_$id", false)

    fun setSubmitClosed(ctx: Context, id: String) {
        prefs(ctx).edit().putBoolean("submit_closed_$id", true).apply()
    }

    /** Nahratie dielu z mobilu na YouTube/Instagram (kľúč pozri [PhonePosts.key]): hotovo a počet pokusov. */
    fun isPostDone(ctx: Context, key: String): Boolean = prefs(ctx).getBoolean("post_done_$key", false)

    /** Zápis je hneď na disku (commit): volá sa pred ťukom na Upload/Share a musí prežiť aj pád appky. */
    fun setPostDone(ctx: Context, key: String) {
        prefs(ctx).edit().putBoolean("post_done_$key", true).commit()
    }

    fun postTries(ctx: Context, key: String): Int = prefs(ctx).getInt("post_tries_$key", 0)

    fun addPostTry(ctx: Context, key: String) {
        prefs(ctx).edit()
            .putInt("post_tries_$key", postTries(ctx, key) + 1)
            .putLong("post_try_at_$key", System.currentTimeMillis())
            .apply()
    }

    /** Čas (ms) posledného pokusu o nahratie z mobilu; 0 = žiadny alebo zo staršej verzie. */
    fun postTryAt(ctx: Context, key: String): Long = prefs(ctx).getLong("post_try_at_$key", 0L)

    private fun today(): String = java.time.LocalDate.now().toString()

    /** Koľko neplatených klipov dnes vyšlo; [key] = `<sada>#<platforma>`, pozri [PhonePosts.capped]. */
    fun freeToday(ctx: Context, key: String): Int =
        if (prefs(ctx).getString("free_day_$key", null) == today()) prefs(ctx).getInt("free_count_$key", 0) else 0

    fun addFreeToday(ctx: Context, key: String) {
        prefs(ctx).edit().putInt("free_count_$key", freeToday(ctx, key) + 1).putString("free_day_$key", today()).apply()
    }

    /** Počty videní pre [key] (`<sada>#<platforma>`) sú dnes už zapísané (pozri [Diag.appendViews]). */
    fun isViewsDone(ctx: Context, key: String): Boolean = prefs(ctx).getString("views_day_$key", null) == today()

    fun setViewsDone(ctx: Context, key: String) {
        prefs(ctx).edit().putString("views_day_$key", today()).apply()
    }

    /** Lokálne založené odoslania do kampane po nahratí z mobilu (JSON pole, pozri [PhonePosts.addLocalSubmit]). */
    fun getLocalSubmits(ctx: Context): String = prefs(ctx).getString("local_submits", "[]") ?: "[]"

    fun setLocalSubmits(ctx: Context, json: String) {
        prefs(ctx).edit().putString("local_submits", json).apply()
    }

    /** Čas (ms), kedy používateľ požiadal o výpis stromu obrazovky; 0 = žiadna požiadavka. */
    fun dumpRequestedAt(ctx: Context): Long = prefs(ctx).getLong("dump_requested_at", 0L)

    fun requestDump(ctx: Context) {
        prefs(ctx).edit().putLong("dump_requested_at", System.currentTimeMillis()).apply()
    }

    fun clearDump(ctx: Context) {
        prefs(ctx).edit().putLong("dump_requested_at", 0L).apply()
    }
}

/** Adresár s výpismi stromu obrazovky (Android/data/sk.brock.nahravac/files/dumps). */
object Dumps {
    fun dir(ctx: Context): File {
        val base = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        return File(base, "dumps").also { it.mkdirs() }
    }

    fun latest(ctx: Context): File? =
        dir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".txt") }?.maxByOrNull { it.lastModified() }
}
