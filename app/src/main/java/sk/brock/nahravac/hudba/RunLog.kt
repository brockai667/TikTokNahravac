package sk.brock.nahravac.hudba

import android.accessibilityservice.AccessibilityService
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityNodeInfo
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Jeden čitateľný denník: logcat (značka NahravacHudba), súbor v appke a kópia v Download/NahravacHudba/
 * (log.txt, posted.jsonl, snímky a stromy obrazovky).
 */
object RunLog {
    const val TAG = "NahravacHudba"
    private const val FOLDER = "NahravacHudba"
    private const val MAX_LOG = 200_000

    private fun now(): String = SimpleDateFormat("dd.MM. HH:mm:ss", Locale.ROOT).format(Date())

    private fun stamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())

    private fun logFile(ctx: Context) = File(ctx.filesDir, "log.txt")

    private fun postedFile(ctx: Context) = File(ctx.filesDir, "posted.jsonl")

    @Synchronized
    fun i(ctx: Context, message: String) {
        Log.i(TAG, message)
        try {
            val f = logFile(ctx)
            if (f.length() > MAX_LOG) f.writeText(f.readText().takeLast(MAX_LOG / 2))
            f.appendText(now() + "  " + message + "\n")
        } catch (e: Exception) {
            Log.w(TAG, "denník sa nedá zapísať: ${e.message}")
        }
    }

    @Synchronized
    fun tail(ctx: Context, lines: Int = 60): String = try {
        logFile(ctx).readLines().takeLast(lines).asReversed().joinToString("\n")
    } catch (e: Exception) {
        ""
    }

    /** Pridá riadok do posted.jsonl a hneď obnoví kópie v Download. */
    @Synchronized
    fun posted(ctx: Context, line: String) {
        i(ctx, "výsledok: " + line.trim())
        try {
            postedFile(ctx).appendText(line)
        } catch (e: Exception) {
            Log.w(TAG, "posted.jsonl sa nedá zapísať: ${e.message}")
        }
        export(ctx)
    }

    @Synchronized
    fun export(ctx: Context) {
        for (f in listOf(logFile(ctx), postedFile(ctx))) {
            if (f.exists()) {
                val mime = if (f.name.endsWith(".txt")) "text/plain" else "application/octet-stream"
                write(ctx, f.name, mime, f.readBytes())
            }
        }
    }

    private fun write(ctx: Context, name: String, mime: String, data: ByteArray) {
        try {
            val resolver = ctx.contentResolver
            val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            var existing: Uri? = null
            resolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf(name, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER%"),
                null,
            )?.use { c -> if (c.moveToFirst()) existing = ContentUris.withAppendedId(collection, c.getLong(0)) }
            val target = existing ?: resolver.insert(
                collection,
                ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER/")
                },
            ) ?: return
            resolver.openOutputStream(target, "wt")?.use { it.write(data) }
        } catch (e: Exception) {
            Log.w(TAG, "$name sa nedá uložiť do Download: ${e.message}")
        }
    }

    /** Snímka obrazovky do Download (Android 11+). */
    fun screenshot(service: AccessibilityService, name: String) {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val done = CountDownLatch(1)
            val executor = Executors.newSingleThreadExecutor()
            val file = "$name-${stamp()}.png"
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                executor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        try {
                            val buffer = screenshot.hardwareBuffer
                            val bitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                ?.copy(Bitmap.Config.ARGB_8888, false)
                            if (bitmap != null) {
                                val out = ByteArrayOutputStream()
                                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                                write(service, file, "image/png", out.toByteArray())
                            }
                            buffer.close()
                        } finally {
                            done.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.w(TAG, "snímka obrazovky zlyhala: $errorCode")
                        done.countDown()
                    }
                },
            )
            done.await(5, TimeUnit.SECONDS)
            executor.shutdown()
        } catch (e: Exception) {
            i(service, "snímka obrazovky sa nedá: ${e.message}")
        }
    }

    /** Strom obrazovky (id, texty, hranice, klikateľnosť, posuvníky) do Download - podklad na doladenie. */
    fun tree(ctx: Context, name: String, nodes: List<AccessibilityNodeInfo>) {
        val out = StringBuilder()
        for (n in nodes) {
            val r = Nodes.bounds(n)
            out.append(n.packageName).append(' ')
                .append(n.className?.toString()?.substringAfterLast('.')).append(' ')
                .append("id=").append(n.viewIdResourceName?.substringAfterLast('/').orEmpty())
                .append(" [").append(r.left).append(',').append(r.top).append("][").append(r.right).append(',').append(r.bottom).append(']')
            if (n.text != null) out.append(" text=\"").append(n.text).append('"')
            if (n.contentDescription != null) out.append(" desc=\"").append(n.contentDescription).append('"')
            if (n.isClickable) out.append(" click")
            if (n.isEditable) out.append(" edit")
            n.rangeInfo?.let { out.append(" range=").append(it.min).append("..").append(it.max).append(" now=").append(it.current) }
            out.append('\n')
        }
        val file = "$name-${stamp()}.txt"
        write(ctx, file, "text/plain", out.toString().toByteArray(Charsets.UTF_8))
        i(ctx, "strom obrazovky: Download/$FOLDER/$file (${nodes.size} prvkov)")
    }
}
