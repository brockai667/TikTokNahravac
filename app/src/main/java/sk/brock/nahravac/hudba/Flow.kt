package sk.brock.nahravac.hudba

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import sk.brock.nahravac.hudba.logic.Job
import sk.brock.nahravac.hudba.logic.SoundSpec

/** Jedno nahratie jedného videa. [specs] sú zvuky na vyskúšanie, keď [wantSound]. */
class Upload(
    val job: Job,
    val uri: Uri,
    val caption: String,
    val title: String,
    val specs: List<SoundSpec>,
    val wantSound: Boolean,
    val isDry: () -> Boolean,
    val markSent: () -> Boolean,
)

/** SOUND = koncept zahodený kvôli zvuku, rozhodne [FlowResult.sound]. */
enum class End { SENT, SENT_UNVERIFIED, DRY_OK, SOUND }

/** [sound] = null, keď sa zvuk v editore nekontroloval. */
class FlowResult(val end: End, val sound: SoundResult?)

fun sendIntent(pkg: String, uri: Uri): Intent = Intent(Intent.ACTION_SEND).apply {
    setPackage(pkg)
    type = "video/mp4"
    putExtra(Intent.EXTRA_STREAM, uri)
    clipData = ClipData.newRawUri("video", uri)
    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
}
