package dev.armbat

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.File

/** Hands the current log to any app (messages, mail, Drive) so a crash can be reported from the phone. */
object LogShare {
    fun share(context: Context) {
        runCatching { ArmbatLog.flush() }
        val log = File(GuestStorage.root(), "logs/current.log")
        if (!log.isFile) return
        val uri = runCatching {
            FileProvider.getUriForFile(context, context.packageName + ".internal.fileprovider", log)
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
