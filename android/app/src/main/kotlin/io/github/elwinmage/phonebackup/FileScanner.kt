package io.github.elwinmage.phonebackup

import android.content.Context
import android.os.Environment
import android.os.storage.StorageManager
import io.github.elwinmage.phonebackup.core.LocalFile
import java.io.File
import java.io.IOException

/** Lists the files of the shared storage (and SD card) to back up. */
object FileScanner {
    /** @param archive kept forever on the server, even once deleted from the phone */
    private class Root(val directory: String, val target: String, val archive: Boolean)

    private val photos = listOf(
        Root("DCIM", "Photos/DCIM", true),
        Root("Pictures", "Photos/Pictures", true),
        Root("Movies", "Photos/Movies", true),
    )
    private val documents = listOf(
        Root("Documents", "Documents/Documents", false),
        Root("Download", "Documents/Download", false),
        Root("Recordings", "Documents/Recordings", false),
    )
    private const val WHATSAPP = "Android/media/com.whatsapp/WhatsApp"
    private val whatsApp = listOf(
        Root("$WHATSAPP/Media", "WhatsApp/Media", true),
        Root("$WHATSAPP/Databases", "WhatsApp/Databases", false),
        Root("$WHATSAPP/Backups", "WhatsApp/Backups", false),
    )

    // WhatsApp keeps dated copies of its database: the server does that already
    private val datedDatabase = Regex("-\\d{4}-\\d{2}-\\d{2}\\.")

    val allowed: Boolean get() = Environment.isExternalStorageManager()

    fun scan(context: Context, withWhatsApp: Boolean): Pair<List<LocalFile>, Set<String>> {
        val roots = photos + documents + if (withWhatsApp) whatsApp else emptyList()
        val files = ArrayList<LocalFile>()
        val volumes = context.getSystemService(StorageManager::class.java).storageVolumes
        for (volume in volumes) {
            val base = volume.directory ?: continue
            // Without this check, an unreadable storage would look like an empty phone
            if (base.list() == null) {
                if (volume.isPrimary) throw IOException("storage not readable")
                continue
            }
            val suffix = if (volume.isPrimary) "" else "-SD"
            for (root in roots) walk(File(base, root.directory), root.target + suffix, root.archive, files)
        }
        // Most recent first: the latest photos are safe soonest
        files.sortByDescending { it.file.lastModified() }
        return files to roots.map { it.target.substringBefore('/') }.toSet()
    }

    private fun walk(directory: File, target: String, archive: Boolean, out: MutableList<LocalFile>) {
        for (child in directory.listFiles() ?: return) {
            val name = child.name
            // Hidden: thumbnails, trash and downloads in progress
            if (name.startsWith(".")) continue
            val path = "$target/$name"
            if (child.isDirectory) {
                walk(child, path, archive, out)
            } else if (child.isFile && !(target == "WhatsApp/Databases" && datedDatabase.containsMatchIn(name))) {
                out.add(LocalFile(path, child, archive))
            }
        }
    }
}
