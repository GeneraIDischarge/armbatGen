package dev.armbat

import android.os.Environment
import android.os.StatFs
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * Finds a game's expansion files on the phone by themselves, so a small build
 * does not have to carry gigabytes of data and the player does not have to
 * pick anything.
 *
 * Accepted sources, in order: the files already in place, loose `.obb` files
 * with the exact name and size anywhere in the usual folders, and any `.zip`
 * there that contains them (the way an OBB download is usually shipped). Only
 * an exact name and byte size counts, so a different game version is never
 * taken by mistake.
 */
object ObbFinder {

    /** Folders worth looking in, and how deep below each one. */
    private fun roots(): List<Pair<File, Int>> {
        val sd = Environment.getExternalStorageDirectory()
        return listOf(
            File(sd, "Download") to 3,
            File(sd, "Downloads") to 3,
            File(sd, "Android/obb") to 2,
            File(sd, "Documents") to 3,
            File(sd, "Telegram") to 4,
            File(sd, "Bluetooth") to 2,
            File(sd, "armbat") to 4,
            sd to 1,
        )
    }

    fun ensure(target: File, required: List<Pair<String, Long>>, progress: (Int) -> Unit) {
        if (required.isEmpty()) return
        target.mkdirs()
        val missing = required.filterNot { (name, size) -> File(target, name).let { it.isFile && it.length() == size } }
        if (missing.isEmpty()) return

        val total = missing.sumOf { it.second }.coerceAtLeast(1)
        val free = StatFs(target.absolutePath).availableBytes
        if (free < total + 64L * 1024 * 1024) {
            error("Not enough free space. Free at least ${(total shr 20) + 64} MB and open the game again.")
        }

        val candidates = scan()
        var done = 0L
        for ((name, size) in missing) {
            val out = File(target, name)
            // A loose file with the right name and size: copy it straight.
            val loose = candidates.firstOrNull { it.name == name && it.length() == size && it.canonicalPath != out.canonicalPath }
            if (loose != null) {
                loose.inputStream().use { write(it, out, size) { n -> done += n; progress((done * 100 / total).toInt()) } }
                continue
            }
            // Otherwise any zip that holds it.
            var found = false
            for (zipFile in candidates.filter { it.extension.equals("zip", true) }) {
                val ok = runCatching {
                    ZipFile(zipFile).use { zip ->
                        val entry = zip.entries().asSequence().firstOrNull {
                            !it.isDirectory && it.name.substringAfterLast('/') == name && it.size == size
                        } ?: return@use false
                        zip.getInputStream(entry).use {
                            write(it, out, size) { n -> done += n; progress((done * 100 / total).toInt()) }
                        }
                        true
                    }
                }.getOrElse { if (it is IllegalStateException) throw it else false }
                if (ok) { found = true; break }
            }
            if (!found) {
                error(
                    "Game data not found.\n\nPut the Gangstar Rio 1.2.2b OBB zip (or the files " +
                        missing.joinToString(", ") { it.first } +
                        ") in your Download folder, then open the game again."
                )
            }
        }
    }

    private fun write(input: InputStream, out: File, size: Long, step: (Int) -> Unit) {
        val part = File(out.parentFile, out.name + ".part")
        part.delete()
        part.outputStream().use { output ->
            val buffer = ByteArray(1 shl 20)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                output.write(buffer, 0, n)
                step(n)
            }
            output.fd.sync()
        }
        if (part.length() != size) {
            part.delete()
            error("Game data copy was incomplete. Open the game again.")
        }
        out.delete()
        if (!part.renameTo(out)) error("Cannot write ${out.name}")
    }

    private fun scan(): List<File> {
        val seen = HashSet<String>()
        val found = ArrayList<File>()
        fun walk(dir: File, depth: Int) {
            val files = dir.listFiles() ?: return
            for (f in files) {
                if (f.isDirectory) {
                    if (depth > 0 && !f.name.startsWith(".")) walk(f, depth - 1)
                } else if (f.extension.equals("obb", true) || f.extension.equals("zip", true)) {
                    if (seen.add(runCatching { f.canonicalPath }.getOrDefault(f.path))) found += f
                }
            }
        }
        for ((root, depth) in roots()) walk(root, depth)
        // Newest first: a fresh download beats an old copy.
        return found.sortedByDescending { it.lastModified() }
    }
}
