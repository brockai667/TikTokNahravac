package sk.brock.nahravac

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Aktualizácia z appky: verzia a APK z vydania s tagom `latest` (nie `/releases/latest/…` - repo má aj vydanie
 * `clip-latest` pre iný telefón). CI k APK pridáva `version.txt` (1. riadok versionName, 2. riadok commit).
 * Sieť len mimo hlavného vlákna; repo je verejné, bez tokenu.
 */
object Updater {
    private const val BASE = "https://github.com/brockai667/TikTokNahravac/releases/download/latest/"
    const val APK_URL = BASE + "app-debug.apk"
    private const val VERSION_URL = BASE + "version.txt"

    private const val TIMEOUT_MS = 20_000
    private const val MAX_APK_BYTES = 200L * 1024 * 1024

    /** Verzia vo vydaní `latest`: [version] = versionName, [sha] = commit (môže byť prázdny). */
    class Remote(val version: String, val sha: String)

    /** Stiahne version.txt; pri chybe IOException. */
    fun fetchRemote(): Remote {
        val conn = open(VERSION_URL)
        try {
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
            val lines = conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8).lines().map { it.trim() }
            val version = lines.getOrNull(0).orEmpty()
            if (version.isEmpty()) throw IOException("prázdny version.txt")
            return Remote(version, lines.getOrNull(1).orEmpty())
        } finally {
            conn.disconnect()
        }
    }

    /** Je vo vydaní iný (novší) build? Podľa commitu, ak ho majú oba; inak podľa versionName. */
    fun isNewer(r: Remote): Boolean {
        val local = BuildConfig.GIT_SHA
        if (r.sha.isNotEmpty() && local.isNotEmpty()) return !r.sha.equals(local, ignoreCase = true)
        return r.version != BuildConfig.VERSION_NAME
    }

    /** Stiahne APK do cacheDir/update/ ([onProgress] 0-100, -1 = neznáma veľkosť); pri chybe IOException. */
    fun download(ctx: Context, onProgress: (Int) -> Unit): File {
        val dir = File(ctx.cacheDir, "update")
        dir.mkdirs()
        val file = File(dir, "app-debug.apk")
        val tmp = File(dir, "app-debug.apk.part")
        val conn = open(APK_URL)
        try {
            if (conn.responseCode != 200) throw IOException("HTTP ${conn.responseCode}")
            val total = conn.contentLengthLong
            var done = 0L
            var last = -2
            conn.inputStream.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (done > MAX_APK_BYTES) throw IOException("súbor je príliš veľký")
                        val percent = if (total > 0) (done * 100 / total).toInt() else -1
                        if (percent != last) {
                            last = percent
                            onProgress(percent)
                        }
                    }
                }
            }
            if (total > 0 && done != total) throw IOException("neúplné stiahnutie")
            if (file.exists()) file.delete()
            if (!tmp.renameTo(file)) throw IOException("súbor sa nedá uložiť")
            return file
        } finally {
            conn.disconnect()
            tmp.delete()
        }
    }

    /** Spustí systémovú inštaláciu stiahnutého APK (prvýkrát systém pýta povolenie inštalovať z tejto appky). */
    fun install(ctx: Context, file: File) {
        val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
    }

    /** Záloha: odkaz na APK v prehliadači. */
    fun openInBrowser(ctx: Context) {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(APK_URL)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.instanceFollowRedirects = true
        conn.useCaches = false
        conn.setRequestProperty("User-Agent", "TikTokNahravac")
        return conn
    }
}
