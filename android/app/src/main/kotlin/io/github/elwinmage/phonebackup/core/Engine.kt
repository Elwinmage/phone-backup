package io.github.elwinmage.phonebackup.core

import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest

/** A file to back up. The first component of [path] is its section. */
class LocalFile(val path: String, val file: File, val archive: Boolean)

/** Remembers hashes, so that a photo is read only once. */
interface HashCache {
    fun get(path: String, size: Long, mtime: Long): String?
    fun put(path: String, size: Long, mtime: Long, sha: String)
}

data class Progress(val done: Int, val total: Int, val sentBytes: Long)

data class Outcome(val files: Int, val newFiles: Int, val skipped: Int, val sentBytes: Long)

class StoppedException : IOException("stopped")

/** Sends what the server lacks, then asks it to create an image. */
class Engine(
    private val api: Api,
    private val cache: HashCache,
    private val stopped: () -> Boolean = { false },
    private val onProgress: (Progress) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val chunk: Long = 8L * 1024 * 1024,
    private val firstPartialMs: Long = 3 * 60_000L,
    private val nextPartialMs: Long = 20 * 60_000L,
) {
    private class Item(val source: LocalFile, val size: Long, val mtime: Long, val sha: String)

    private val entries = ArrayList<List<Any>>()
    private val unread = ArrayList<String>()
    private var sent = 0L

    /** Files still to be handled when the last run ended, for the status report. */
    var pending = 0
        private set

    fun run(files: List<LocalFile>, sections: Set<String>): Outcome {
        pending = files.size
        var nextPartial = clock() + firstPartialMs
        for (batch in files.chunked(BATCH)) {
            val items = batch.mapNotNull { source ->
                checkStopped()
                hash(source).also { if (it == null) unread.add(source.path) }
            }
            val missing = HashMap(if (items.isEmpty()) emptyMap() else api.missing(items.map { it.sha }.distinct()))
            for (item in items) {
                val have = missing[item.sha]
                if (have != null) {
                    if (!upload(item, have)) {
                        unread.add(item.source.path)
                        pending--
                        continue
                    }
                    missing.remove(item.sha)
                }
                entries.add(listOf(item.source.path, item.sha, item.size, item.mtime / 1000, item.source.archive))
                pending--
                onProgress(Progress(files.size - pending, files.size, sent))
                // During a long first backup, make what was sent restorable
                if (sent > 0 && clock() >= nextPartial) {
                    commit(sections, true)
                    nextPartial = clock() + nextPartialMs
                }
            }
            pending = files.size - entries.size - unread.size
        }
        checkStopped()
        val result = commit(sections, false)
        return Outcome(
            (result["files"] as Number).toInt(),
            (result["new_files"] as Number).toInt(),
            unread.size,
            sent,
        )
    }

    private fun commit(sections: Set<String>, partial: Boolean): Map<String, Any?> =
        api.commit(mapOf("files" to entries, "sections" to sections, "partial" to partial, "keep" to unread))

    private fun checkStopped() {
        if (stopped()) throw StoppedException()
    }

    private fun hash(source: LocalFile): Item? {
        val file = source.file
        val size = file.length()
        val mtime = maxOf(0, file.lastModified())
        cache.get(source.path, size, mtime)?.let { return Item(source, size, mtime, it) }
        val digest = MessageDigest.getInstance("SHA-256")
        var count = 0L
        try {
            FileInputStream(file).use { input ->
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                    count += n
                    checkStopped()
                }
            }
        } catch (e: StoppedException) {
            throw e
        } catch (e: IOException) {
            return null // unreadable: the server keeps its last version
        }
        val sha = hex(digest.digest())
        // Written to while being read: hashed again next time
        if (count == size && file.lastModified() == mtime) cache.put(source.path, size, mtime, sha)
        return Item(source, count, mtime, sha)
    }

    /** Returns false when the file changed meanwhile: the next backup takes it. */
    private fun upload(item: Item, have: Long): Boolean {
        var offset = have
        var failures = 0
        while (true) {
            checkStopped()
            val file = item.source.file
            if (file.length() != item.size) return false
            val length = minOf(chunk, item.size - offset)
            try {
                api.put(item.sha, file, offset, length, item.size)
                sent += length
                offset += length
                failures = 0
                if (offset >= item.size) return true
                continue
            } catch (e: ApiException) {
                if (e.status == 422) return false
                // 416: the server has another offset, 400: upload interrupted
                if (e.status != 416 && e.status != 400 && e.status != 409) throw e
                if (++failures > RETRIES) throw e
            } catch (e: IOException) {
                if (!file.canRead()) return false
                if (++failures > RETRIES) throw e
                Thread.sleep(1000L * failures)
            }
            offset = api.missing(listOf(item.sha))[item.sha] ?: return true
        }
    }

    private companion object {
        const val BATCH = 200
        const val RETRIES = 4
    }
}
