package dev.armbat

import android.content.Context
import android.os.StatFs
import java.io.File
import java.util.zip.ZipFile

/**
 * A game shipped inside this APK.
 *
 * A single-game build carries the archive under `assets/bundle/game.apk` and
 * its expansion files under `assets/bundle/obb/`. On first start they are
 * copied out once: the archive into the library, the expansion files into the
 * game's obb folder with their original names (a game opens the exact file
 * name it was built for, so they are not renamed). The shell then starts the
 * game straight away instead of showing the library.
 *
 * The entries are read with ZipFile from the APK itself rather than through
 * AssetManager: an expansion file can be past 2 GB, which AssetManager's
 * int-sized lengths do not survive.
 */
object GameBundle {
    private const val PREFIX = "assets/bundle/"
    private const val GAME = PREFIX + "game.apk"
    private const val OBB = PREFIX + "obb/"
    private const val PREFS = "game_bundle"

    /** Whether this build carries a game at all. Cheap: one central-directory lookup. */
    fun present(context: Context): Boolean = runCatching {
        ZipFile(context.applicationInfo.sourceDir).use { it.getEntry(GAME) != null }
    }.getOrDefault(false)

    /**
     * Copies whatever is missing or stale and returns the package to start.
     * [progress] gets 0..100. Throws with a readable message on failure.
     */
    fun install(context: Context, progress: (Int) -> Unit): String {
        val source = File(context.applicationInfo.sourceDir)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // The APK's own timestamp changes with every install or update, so a
        // new build re-checks its files once and an unchanged one skips the work.
        val stamp = "${source.length()}:${source.lastModified()}"
        ZipFile(source).use { zip ->
            val gameEntry = zip.getEntry(GAME) ?: error("No bundled game")
            val packageName = prefs.getString("package", null)
                ?.takeIf { prefs.getString("stamp", null) == stamp }
            if (packageName != null && File(prefs.getString("apk", "")!!).isFile) {
                return packageName
            }

            val root = GuestStorage.root()
            if (!root.isDirectory && !root.mkdirs()) error("Cannot create ${root.path}")

            val obbEntries = zip.entries().asSequence()
                .filter { it.name.startsWith(OBB) && !it.isDirectory && it.name.endsWith(".obb") }
                .toList()
            val total = (gameEntry.size + obbEntries.sumOf { it.size }).coerceAtLeast(1)
            var done = 0L

            fun copy(entry: java.util.zip.ZipEntry, target: File) {
                if (target.isFile && target.length() == entry.size) {
                    done += entry.size
                    progress((done * 100 / total).toInt())
                    return
                }
                target.parentFile?.mkdirs()
                val free = StatFs(target.parentFile!!.absolutePath).availableBytes
                if (free < entry.size + 64L * 1024 * 1024) {
                    error("Not enough free space. Free at least ${(entry.size shr 20) + 64} MB and open the game again.")
                }
                val part = File(target.parentFile, target.name + ".part")
                part.delete()
                zip.getInputStream(entry).use { input ->
                    part.outputStream().use { output ->
                        val buffer = ByteArray(1 shl 20)
                        var last = -1
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            done += n
                            val pct = (done * 100 / total).toInt()
                            if (pct != last) { last = pct; progress(pct) }
                        }
                        output.fd.sync()
                    }
                }
                if (part.length() != entry.size) {
                    part.delete()
                    error("Game data copy was incomplete. Open the game again.")
                }
                target.delete()
                if (!part.renameTo(target)) error("Cannot write ${target.name}")
            }

            // The archive goes to a private staging name first, so its package
            // can be read before it gets its library name.
            val staged = File(root, ".bundle-game.apk")
            copy(gameEntry, staged)
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageArchiveInfo(staged.absolutePath, 0)
                ?: error("Bundled game is unreadable")
            val pkg = info.packageName
            val name = "$pkg-${info.versionName ?: "app"}".replace(Regex("[^A-Za-z0-9._-]"), "_") + ".apk"
            val apk = File(root, name)
            if (!(apk.isFile && apk.length() == staged.length())) {
                apk.delete()
                if (!staged.renameTo(apk)) {
                    staged.copyTo(apk, overwrite = true)
                    staged.delete()
                }
            } else {
                staged.delete()
            }
            // Other builds of the same game would show up as a second tile.
            root.listFiles { f -> f.isFile && f.name.startsWith("$pkg-") && f.name.endsWith(".apk") && f != apk }
                ?.forEach { it.delete() }

            GuestStorage.ensure(pkg)
            val obbDir = GuestStorage.obbDir(pkg)
            for (entry in obbEntries) {
                copy(entry, File(obbDir, entry.name.substringAfterLast('/')))
            }
            progress(100)
            prefs.edit()
                .putString("package", pkg)
                .putString("apk", apk.absolutePath)
                .putString("stamp", stamp)
                .apply()
            return pkg
        }
    }
}
