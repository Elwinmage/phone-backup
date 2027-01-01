package io.github.elwinmage.phonebackup.core

import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Runs the engine of the app against the real receiver (needs python3 and openssl). */
class EngineTest {
    private val dir: File = Files.createTempDirectory("phone-backup").toFile()
    private val serverDir = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "server") }.first { File(it, "phone_backup").isDirectory }
    private val port = ServerSocket(0).use { it.localPort }
    private val config = File(dir, "config.toml")
    private val phone = File(dir, "phone").apply { mkdirs() }
    private lateinit var server: Process
    private val all = setOf("Photos", "Contacts")

    private class MemoryCache : HashCache {
        val map = HashMap<Triple<String, Long, Long>, String>()
        var hits = 0
        override fun get(path: String, size: Long, mtime: Long) =
            map[Triple(path, size, mtime)]?.also { hits++ }
        override fun put(path: String, size: Long, mtime: Long, sha: String) {
            map[Triple(path, size, mtime)] = sha
        }
    }

    private fun command(vararg args: String): Process =
        ProcessBuilder("python3", "-m", "phone_backup", "-c", config.path, *args)
            .directory(serverDir).redirectErrorStream(true)
            .redirectOutput(File(dir, "${args[0]}.log")).start()

    @Before
    fun start() {
        config.writeText(
            """
            data_dir = "$dir/data"
            state_dir = "$dir/state"
            listen = "127.0.0.1"
            port = $port
            home_ssid = "HOME"
            min_free_gb = 0
            """.trimIndent(),
        )
        startServer()
    }

    private fun startServer() {
        server = command("serve")
        repeat(100) {
            try {
                java.net.Socket("127.0.0.1", port).close()
                return
            } catch (e: IOException) {
                Thread.sleep(100)
            }
        }
        error(File(dir, "serve.log").readText())
    }

    @After
    fun stop() {
        server.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        dir.deleteRecursively()
    }

    private fun code(action: String = "pair"): String {
        command(action, "Galaxy Test").waitFor()
        return Regex("Code: +(\\S+)").find(File(dir, "$action.log").readText())!!.groupValues[1]
    }

    private fun pair() = Api.pair("127.0.0.1", port, code().lowercase(), "SM-TEST")

    private fun local(path: String, content: ByteArray, archive: Boolean = false): LocalFile {
        val file = File(phone, path)
        file.parentFile!!.mkdirs()
        file.writeBytes(content)
        file.setLastModified(1_700_000_000_000)
        return LocalFile(path, file, archive)
    }

    private fun images() = File(dir, "data/galaxy-test").listFiles()!!
        .filter { it.name.matches(Regex("\\d{8}-\\d{6}")) }.sortedBy { it.name }

    @Test
    fun backsUpAndDeduplicates() {
        val result = pair()
        assertEquals("Galaxy Test", result.name)
        assertEquals("HOME", result.homeSsid)
        val api = Api(result.pairing)
        val photo = ByteArray(300_000).also { Random(1).nextBytes(it) }
        val files = listOf(
            local("Contacts/contacts.vcf", "BEGIN:VCARD".toByteArray()),
            local("Photos/DCIM/été \"😀\".jpg", photo, true),
            local("Photos/DCIM/copy.jpg", photo, true),
            local("Photos/DCIM/empty", ByteArray(0), true),
        )
        val cache = MemoryCache()
        val first = Engine(api, cache, chunk = 100_000).run(files, all)
        assertEquals(4, first.files)
        assertEquals(300_011, first.sentBytes)
        val saved = File(images().single(), "tree/Photos/DCIM/été \"😀\".jpg")
        assertArrayEquals(photo, saved.readBytes())
        assertEquals(1_700_000_000_000, saved.lastModified())

        val second = Engine(api, cache).run(files, all)
        assertEquals(0, second.sentBytes)
        assertEquals(4, cache.hits)
        assertEquals(2, images().size)
    }

    @Test
    fun resumesAfterStop() {
        val api = Api(pair().pairing)
        val data = ByteArray(1_000_000).also { Random(2).nextBytes(it) }
        val files = listOf(local("Photos/video.mp4", data, true))
        var checks = 0
        val stopped = Engine(api, MemoryCache(), stopped = { ++checks > 9 }, chunk = 100_000)
        assertThrows(StoppedException::class.java) { stopped.run(files, all) }
        assertEquals(1, stopped.pending)
        assertTrue(images().isEmpty())
        val end = Engine(api, MemoryCache(), chunk = 100_000).run(files, all)
        assertTrue("${end.sentBytes}", end.sentBytes in 1 until 1_000_000)
        assertArrayEquals(data, File(images().single(), "tree/Photos/video.mp4").readBytes())
    }

    @Test
    fun survivesServerRestart() {
        val api = Api(pair().pairing)
        val files = listOf(local("Photos/a.jpg", ByteArray(500_000) { 7 }, true))
        var restarted = false
        val engine = Engine(api, MemoryCache(), chunk = 100_000, stopped = {
            if (!restarted && File(dir, "data/galaxy-test/.incoming").listFiles()?.isNotEmpty() == true) {
                restarted = true
                server.destroyForcibly().waitFor()
                startServer()
            }
            false
        })
        assertEquals(1, engine.run(files, all).files)
        assertTrue(restarted)
    }

    @Test
    fun partialImageDuringALongBackup() {
        val api = Api(pair().pairing)
        val files = (1..5).map { local("Photos/$it.jpg", ByteArray(10) { _ -> it.toByte() }, true) }
        var now = 0L
        var seen = false
        Engine(api, MemoryCache(), clock = { now += 60_000; now }, onProgress = {
            seen = seen || images().any { image -> "partial" in File(image, "summary").readText() }
        }, firstPartialMs = 60_000).run(files, all)
        assertTrue(seen)
        assertEquals("Status: success", File(images().single(), "summary").readLines().last())
    }

    @Test
    fun unreadableFileKeepsItsLastVersion() {
        val api = Api(pair().pairing)
        val file = local("Contacts/contacts.vcf", "v1".toByteArray())
        Engine(api, MemoryCache()).run(listOf(file), all)
        val gone = LocalFile(file.path, File(phone, "missing"), false)
        val photo = local("Photos/a.jpg", ByteArray(3), true)
        assertEquals(1, Engine(api, MemoryCache()).run(listOf(gone, photo), all).skipped)
        assertEquals("v1", File(images().last(), "tree/Contacts/contacts.vcf").readText())
    }

    @Test
    fun refusesAnotherServerAndWrongCode() {
        val good = pair().pairing
        val error = assertThrows(IOException::class.java) {
            Api(good.copy(fingerprint = "0".repeat(64))).hello()
        }
        assertFalse(error is ApiException)
        val denied = assertThrows(ApiException::class.java) { Api.pair("127.0.0.1", port, "AAAA", "x") }
        assertEquals(403, denied.status)
        assertEquals(403, assertThrows(ApiException::class.java) { Api(good.copy(token = "x")).hello() }.status)
    }

    private fun stored(): Map<String, List<Any?>> = File(dir, "data").walkTopDown().associate {
        it.path to listOf(it.length(), it.lastModified(), if (it.isFile) it.readBytes().contentHashCode() else 0)
    }

    @Test
    fun restoresOnAnotherPhoneWithoutTouchingTheServer() {
        val photo = ByteArray(1_000_000).also { Random(3).nextBytes(it) }
        val first = pair()
        assertFalse(first.restore)
        Engine(Api(first.pairing), MemoryCache()).run(
            listOf(
                local("Photos/DCIM/Camera/a.jpg", photo, true),
                local("Photos/DCIM-SD/Camera/a.jpg", "other".toByteArray(), true),
                local("Photos/DCIM/empty.jpg", ByteArray(0), true),
                local("WhatsApp/Databases/msgstore.db.crypt15", "db".toByteArray()),
                local("Contacts/contacts.vcf", "BEGIN:VCARD".toByteArray()),
            ),
            setOf("Photos", "Contacts", "WhatsApp"),
        )
        val before = stored()
        val result = Api.pair("127.0.0.1", port, code("restore"), "NEW")
        assertTrue(result.restore)
        val api = Api(result.pairing)
        val image = api.images().single()
        assertEquals(5, image.files)
        val files = api.manifest(image.name).associateBy { it.path }
        val storage = File(dir, "new").apply { mkdirs() }
        fun target(path: String) = File(storage, RestorePaths.target(path)!!)

        // stopped in the middle, then resumed
        val path = "Photos/DCIM/Camera/a.jpg"
        var received = 0
        assertThrows(StoppedException::class.java) {
            Downloader(api, MemoryCache(), { received > 300_000 }, { received += it })
                .restore(files[path]!!, target(path), true)
        }
        assertFalse(target(path).exists())
        received = 0
        val cache = MemoryCache()
        val downloader = Downloader(api, cache, onBytes = { received += it })
        assertEquals(Restored.WRITTEN, downloader.restore(files[path]!!, target(path), true).first)
        assertTrue("$received", received in 1..700_000)
        assertArrayEquals(photo, target(path).readBytes())
        assertEquals(1_700_000_000_000, target(path).lastModified())
        assertEquals(Restored.PRESENT, downloader.restore(files[path]!!, target(path), true).first)

        // same name, other content: both are kept, and a second run adds nothing
        val card = "Photos/DCIM-SD/Camera/a.jpg"
        repeat(2) { downloader.restore(files[card]!!, target(card), true) }
        assertEquals("other", File(storage, "DCIM/Camera/a (1).jpg").readText())
        assertEquals(2, File(storage, "DCIM/Camera").list()!!.size)
        val empty = "Photos/DCIM/empty.jpg"
        assertEquals(Restored.WRITTEN, downloader.restore(files[empty]!!, target(empty), true).first)

        // a database already used by WhatsApp is never replaced
        val database = "WhatsApp/Databases/msgstore.db.crypt15"
        target(database).apply { parentFile!!.mkdirs(); writeText("new") }
        assertEquals(Restored.KEPT, downloader.restore(files[database]!!, target(database), false).first)
        assertEquals("new", target(database).readText())

        // the access of this phone is read-only, and nothing changed on the server
        val refused = assertThrows(ApiException::class.java) {
            Engine(api, MemoryCache()).run(listOf(local("Contacts/contacts.vcf", ByteArray(1))), all)
        }
        assertEquals(403, refused.status)
        assertEquals(before, stored())
    }

    @Test
    fun json() {
        val value = mapOf("a" to listOf(1L, 2.5, true, null, "é\"\\\n\u2028😀"), "b" to emptyMap<String, Any>())
        assertEquals(value, Json.read(Json.write(value)))
        for (bad in listOf("", "{", "[1,]", "{\"a\"}", "\"\\u12", "1 2", "{\"a\":1,}")) {
            assertThrows(bad, IllegalArgumentException::class.java) { Json.read(bad) }
        }
    }
}
