package io.github.elwinmage.phonebackup.core

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.helpers.DefaultHandler

/** Where a saved file goes on a phone. */
object RestorePaths {
    private val roots = mapOf(
        "Photos/DCIM" to "DCIM",
        "Photos/Pictures" to "Pictures",
        "Photos/Movies" to "Movies",
        "Documents/Documents" to "Documents",
        "Documents/Download" to "Download",
        "Documents/Recordings" to "Recordings",
        "WhatsApp/Media" to "Android/media/com.whatsapp/WhatsApp/Media",
        "WhatsApp/Databases" to "Android/media/com.whatsapp/WhatsApp/Databases",
        "WhatsApp/Backups" to "Android/media/com.whatsapp/WhatsApp/Backups",
    )

    /** Path relative to the shared storage, or null for what is not a plain file there. */
    fun target(path: String): String? {
        val parts = path.split('/')
        if (parts.size < 3 || parts.any { it.isEmpty() || it == "." || it == ".." }) return null
        // What was on a SD card goes to the internal storage: the new phone may have no card
        val root = roots["${parts[0]}/${parts[1].removeSuffix("-SD")}"] ?: return null
        return (listOf(root) + parts.drop(2)).joinToString("/")
    }

    /**
     * Files of the shared storage, with their target. The WhatsApp database
     * first, small and needed before the application is opened, then the most recent.
     */
    fun plan(files: List<RemoteFile>): List<Pair<RemoteFile, String>> {
        val (databases, others) = files.mapNotNull { file -> target(file.path)?.let { file to it } }
            .partition { it.first.path.startsWith("WhatsApp/Databases/") }
        return databases + others.sortedByDescending { it.first.mtimeMs }
    }
}

/**
 * Order of a restoration. Android kills an application that stops being the
 * default one for SMS: nothing else is copied until that change is over, and
 * the progress is stored, never only kept in memory.
 */
object RestorePlan {
    enum class Step { MESSAGES, GIVE_SMS_BACK, REST, FINISHED }

    const val MESSAGES = "Messages"

    /** Files have no end of their own: this stands for all of them in the sections done. */
    const val FILES = "files"

    fun next(chosen: Set<String>, done: Set<String>, smsRole: Boolean): Step = when {
        MESSAGES in chosen && MESSAGES !in done -> Step.MESSAGES
        FILES in done -> Step.FINISHED
        smsRole -> Step.GIVE_SMS_BACK
        else -> Step.REST
    }
}

enum class Restored {
    /** Written on the phone. */
    WRITTEN,

    /** The same content was already there. */
    PRESENT,

    /** Another file has this name, and was left alone. */
    KEPT,

    /** Android refused the file. */
    REFUSED,
}

/** Copies files from the server to the phone. Never overwrites, and resumes. */
class Downloader(
    private val api: Api,
    private val cache: HashCache,
    private val stopped: () -> Boolean = { false },
    private val onBytes: (Int) -> Unit = {},
    private val pause: (Long) -> Unit = Thread::sleep,
) {
    /** @param rename when another file has this name, write next to it instead of skipping */
    fun restore(file: RemoteFile, target: File, rename: Boolean): Pair<Restored, File> {
        var free = target
        var n = 0
        while (free.exists()) {
            if (sameContent(file, free)) return Restored.PRESENT to free
            if (!rename) return Restored.KEPT to free
            n++
            free = File(target.parentFile, "${target.nameWithoutExtension} ($n)${extension(target)}")
        }
        val parent = free.parentFile!!
        val part = File(parent, ".${file.sha.take(40)}.part")
        try {
            if (!parent.isDirectory && !parent.mkdirs()) return Restored.REFUSED to free
            part.createNewFile()
        } catch (e: IOException) {
            return Restored.REFUSED to free
        }
        download(file, part)
        if (!part.renameTo(free)) {
            part.delete()
            return Restored.REFUSED to free
        }
        free.setLastModified(file.mtimeMs)
        remember(file, free)
        return Restored.WRITTEN to free
    }

    /** Fetch a content, whatever file it lands in. */
    fun download(file: RemoteFile, part: File) {
        var failures = 0
        while (true) {
            if (stopped()) throw StoppedException()
            try {
                if (part.length() > file.size) part.delete()
                if (part.length() < file.size) {
                    api.download(file.sha, part) {
                        onBytes(it)
                        if (stopped()) throw StoppedException()
                    }
                }
                part.createNewFile()
                if (hash(part) == file.sha) return
                part.delete()
                throw IOException("${file.path}: damaged during the transfer")
            } catch (e: StoppedException) {
                throw e
            } catch (e: ApiException) {
                throw e
            } catch (e: IOException) {
                if (++failures > RETRIES) throw e
                pause(1000L * failures)
            }
        }
    }

    private fun sameContent(file: RemoteFile, found: File): Boolean {
        if (found.length() != file.size) return false
        val known = cache.get(key(found), found.length(), found.lastModified())
        if (known != null) return known == file.sha
        if (hash(found) != file.sha) return false
        remember(file, found)
        return true
    }

    private fun remember(file: RemoteFile, found: File) =
        cache.put(key(found), found.length(), found.lastModified(), file.sha)

    // Not the keys of the backup, which are relative paths
    private fun key(file: File) = "restored:${file.path}"

    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
                if (stopped()) throw StoppedException()
            }
        }
        return hex(digest.digest())
    }

    private fun extension(file: File) = if (file.extension.isEmpty()) "" else ".${file.extension}"

    private companion object {
        const val RETRIES = 5
    }
}

/** Reads the sms.xml written by this application. */
object SmsXml {
    fun read(input: InputStream, onSms: (Map<String, String>) -> Unit) {
        SAXParserFactory.newInstance().newSAXParser().parse(
            input,
            object : DefaultHandler() {
                override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
                    if (qName != "sms" && localName != "sms") return
                    val sms = HashMap<String, String>()
                    for (i in 0 until attributes.length) {
                        val name = attributes.getQName(i).ifEmpty { attributes.getLocalName(i) }
                        // Absent values are written "null"
                        if (attributes.getValue(i) != "null") sms[name] = attributes.getValue(i)
                    }
                    onSms(sms)
                }
            },
        )
    }
}
