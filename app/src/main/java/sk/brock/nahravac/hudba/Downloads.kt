package sk.brock.nahravac.hudba

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Sťahovanie feedu a videa. Video ide do DCIM/NahravacHudba/, aby ho videl TikTok, Instagram aj YouTube. */
object Downloads {
    private const val FOLDER = "NahravacHudba"
    private const val MAX_VIDEO = 200L * 1024 * 1024

    /**
     * Video ostáva v galérii len 20 minút: naučený postup pôvodnej appky vyberá v galérii podľa polohy, takže naše
     * video by mohlo ísť na cudzí účet. 20 minút je aj najmenší odstup nášho behu od ďalšieho klipu (Gates).
     */
    private const val KEEP_MS = 20L * 60 * 1000

    private fun open(url: String): HttpURLConnection {
        require(url.startsWith("https://")) { "len https adresy" }
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 30_000
        c.useCaches = false
        c.instanceFollowRedirects = true
        c.setRequestProperty("Cache-Control", "no-cache")
        c.setRequestProperty("User-Agent", "NahravacHudba")
        return c
    }

    fun text(url: String): String {
        val c = open(url)
        try {
            if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
            return c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            c.disconnect()
        }
    }

    /** Stiahne video, overí sha256 (ak je vo feede) a uloží ho do galérie. */
    fun video(ctx: Context, url: String, sha256: String?, name: String): Uri {
        cleanup(ctx)
        val tmp = File(ctx.cacheDir, name)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val c = open(url)
            try {
                if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
                c.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        var total = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_VIDEO) throw IllegalStateException("video je priveľké")
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                        }
                    }
                }
            } finally {
                c.disconnect()
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
            if (sha256 != null && !hash.equals(sha256, ignoreCase = true)) {
                throw IllegalStateException("nesedí kontrolný súčet videa")
            }
            return publish(ctx, tmp, name)
        } finally {
            tmp.delete()
        }
    }

    private fun publish(ctx: Context, file: File, name: String): Uri {
        val resolver = ctx.contentResolver
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        delete(ctx, "${MediaStore.MediaColumns.DISPLAY_NAME}=?", arrayOf(name))
        val uri = resolver.insert(
            collection,
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/$FOLDER/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            },
        ) ?: throw IllegalStateException("video sa nedá vložiť do galérie")
        val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("video sa nedá zapísať")
        out.use { o -> file.inputStream().use { it.copyTo(o) } }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return uri
    }

    /** Zmaže naše videá staršie než 20 minút (len z nášho priečinka). */
    fun cleanup(ctx: Context) {
        val before = (System.currentTimeMillis() - KEEP_MS) / 1000
        delete(ctx, "${MediaStore.MediaColumns.DATE_ADDED}<?", arrayOf(before.toString()))
    }

    private fun delete(ctx: Context, extra: String, args: Array<String>) {
        try {
            val resolver = ctx.contentResolver
            val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            resolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND $extra",
                arrayOf("${Environment.DIRECTORY_DCIM}/$FOLDER%", *args),
                null,
            )?.use { c ->
                while (c.moveToNext()) resolver.delete(ContentUris.withAppendedId(collection, c.getLong(0)), null, null)
            }
        } catch (e: Exception) {
            RunLog.i(ctx, "staré video sa nedá zmazať: ${e.message}")
        }
    }
}
