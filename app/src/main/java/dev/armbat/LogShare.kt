package dev.armbat

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File

/**
 * Hands the log to any app (messages, mail, Drive). The shared file is the
 * container's own log followed by the system log of this app's processes,
 * which is where the guest's Java code (and its exceptions) writes.
 */
object LogShare {
    fun share(context: Context) {
        runCatching { ArmbatLog.flush() }
        val dir = File(GuestStorage.root(), "logs")
        val log = File(dir, "current.log")
        val full = File(dir, "full.log")
        runCatching {
            full.outputStream().use { out ->
                if (log.isFile) log.inputStream().use { it.copyTo(out) }
                out.write("\n======== system log (this app) ========\n".toByteArray())
                val proc = ProcessBuilder("logcat", "-d", "-v", "threadtime", "-t", "6000")
                    .redirectErrorStream(true)
                    .start()
                proc.inputStream.use { it.copyTo(out) }
                proc.waitFor()
            }
        }.onFailure { ArmbatLog.w("LogShare", "system log: $it") }
        val target = if (full.isFile && full.length() > 0) full else log
        if (!target.isFile) return
        val uri = runCatching {
            FileProvider.getUriForFile(context, context.packageName + ".internal.fileprovider", target)
        }.getOrNull() ?: return
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, "Gangstar Rio log")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        val chooser = Intent.createChooser(send, "Share log").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(chooser) }
    }
}
