package io.github.elwinmage.phonebackup.core

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URL
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** What a phone needs to reach its server. */
data class Pairing(val host: String, val port: Int, val fingerprint: String, val token: String)

/** @param restore the server only lets this phone read the backups of another one */
data class PairResult(val pairing: Pairing, val name: String, val homeSsid: String, val restore: Boolean)

/** An image available on the server. */
data class Image(val name: String, val partial: Boolean, val files: Int, val size: Long)

class RemoteFile(val path: String, val sha: String, val size: Long, val mtimeMs: Long)

class ApiException(val status: Int, message: String) : IOException(message)

/** The server that answered is not the one this phone was paired with. */
class WrongServerException : IOException("certificate mismatch")

fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

class Api(private val pairing: Pairing) {
    private val trust = PinnedTrust(pairing.fingerprint)
    private val sockets = context(trust).socketFactory

    fun hello(): Map<String, Any?> = json("GET", "/v1/hello", null, HELLO_TIMEOUT)

    /** Contents unknown to the server, with the number of bytes it already has. */
    fun missing(hashes: Collection<String>): Map<String, Long> {
        val result = json("POST", "/v1/missing", mapOf("hashes" to hashes))["missing"] as? Map<*, *>
            ?: throw IOException("unexpected answer")
        return result.entries.associate { (sha, have) -> sha as String to (have as Number).toLong() }
    }

    fun put(sha: String, file: File, offset: Long, length: Long, total: Long) {
        val connection = open("PUT", "/v1/objects/$sha?offset=$offset&total=$total", TIMEOUT)
        connection.doOutput = true
        connection.setFixedLengthStreamingMode(length)
        RandomAccessFile(file, "r").use { input ->
            input.seek(offset)
            val buffer = ByteArray(BUFFER)
            var left = length
            // The server may refuse early (disk full): then the answer explains why
            try {
                connection.outputStream.use { out ->
                    while (left > 0) {
                        val n = input.read(buffer, 0, minOf(left, BUFFER.toLong()).toInt())
                        if (n < 0) throw IOException("file truncated during the backup")
                        out.write(buffer, 0, n)
                        left -= n
                    }
                }
            } catch (e: IOException) {
                connection.disconnect()
                throw e
            }
        }
        answer(connection)
    }

    fun images(): List<Image> = (json("GET", "/v1/images", null)["images"] as List<*>).map {
        val image = it as Map<*, *>
        Image(
            image["image"] as String,
            image["partial"] as Boolean,
            (image["files"] as Number).toInt(),
            (image["size"] as Number).toLong(),
        )
    }

    fun manifest(image: String): List<RemoteFile> =
        (json("GET", "/v1/images/$image", null)["files"] as List<*>).map {
            val (path, sha, size, mtime) = it as List<*>
            RemoteFile(path as String, sha as String, (size as Number).toLong(), (mtime as Number).toLong() * 1000)
        }

    /** Append to [file] what it lacks of a stored content. */
    fun download(sha: String, file: File, onBytes: (Int) -> Unit) {
        val connection = open("GET", "/v1/objects/$sha?offset=${file.length()}", TIMEOUT)
        if (connection.responseCode != 200) {
            answer(connection)
            throw IOException("unexpected answer")
        }
        try {
            val expected = file.length() + connection.contentLengthLong
            connection.inputStream.use { input ->
                FileOutputStream(file, true).use { out ->
                    val buffer = ByteArray(BUFFER)
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        onBytes(n)
                    }
                }
            }
            if (file.length() != expected) throw IOException("connection interrupted")
        } catch (e: Exception) {
            connection.disconnect() // do not read the rest of the file for nothing
            throw e
        }
    }

    fun commit(body: Map<String, Any?>): Map<String, Any?> = json("POST", "/v1/commit", body, COMMIT_TIMEOUT)

    fun report(body: Map<String, Any?>): Map<String, Any?> = json("POST", "/v1/report", body)

    private fun json(method: String, path: String, body: Any?, timeout: Int = TIMEOUT): Map<String, Any?> {
        val connection = open(method, path, timeout)
        send(connection, body)
        return answer(connection)
    }

    private fun open(method: String, path: String, timeout: Int): HttpsURLConnection {
        val connection = connect(pairing.host, pairing.port, path, sockets, method, timeout)
        // Only written once the TLS handshake, hence the pinning, succeeded
        connection.setRequestProperty("Authorization", "Bearer ${pairing.token}")
        return connection
    }

    companion object {
        private const val BUFFER = 256 * 1024
        private const val HELLO_TIMEOUT = 5_000
        private const val TIMEOUT = 60_000

        // Building an image of tens of thousands of files takes a while
        private const val COMMIT_TIMEOUT = 600_000

        fun normalizeCode(code: String): String = code.uppercase().filter { it in 'A'..'Z' || it in '0'..'9' }

        fun proof(code: String, vararg parts: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(code.toByteArray(), "HmacSHA256"))
            return hex(mac.doFinal(parts.joinToString("|").toByteArray()))
        }

        /**
         * Pair with a server from a single-use code, which is never sent.
         * Both sides prove they know it, over the certificate they see.
         */
        fun pair(host: String, port: Int, rawCode: String, model: String): PairResult {
            val code = normalizeCode(rawCode)
            // Read the certificate first, then talk only to its owner
            val probe = PinnedTrust(null)
            val hello = connect(host, port, "/v1/hello", context(probe).socketFactory, "GET", HELLO_TIMEOUT)
            hello.responseCode
            hello.disconnect()
            val fingerprint = probe.seen ?: throw IOException("no certificate")

            val sockets = context(PinnedTrust(fingerprint)).socketFactory
            val connection = connect(host, port, "/v1/pair", sockets, "POST", TIMEOUT)
            send(connection, mapOf("proof" to proof(code, "client", fingerprint), "model" to model))
            val reply = answer(connection)
            val token = reply["token"] as String
            if (reply["proof"] != proof(code, "server", fingerprint, token)) throw WrongServerException()
            return PairResult(
                Pairing(host, port, fingerprint, token),
                reply["name"] as String,
                reply["home_ssid"] as? String ?: "",
                reply["mode"] == "restore",
            )
        }

        private fun connect(
            host: String,
            port: Int,
            path: String,
            sockets: javax.net.ssl.SSLSocketFactory,
            method: String,
            timeout: Int,
        ): HttpsURLConnection {
            val connection = URL("https", host, port, path).openConnection() as HttpsURLConnection
            connection.sslSocketFactory = sockets
            // The pinned certificate identifies the server, whatever its address
            connection.setHostnameVerifier { _, _ -> true }
            connection.requestMethod = method
            connection.connectTimeout = HELLO_TIMEOUT
            connection.readTimeout = timeout
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            return connection
        }

        private fun context(trust: PinnedTrust): SSLContext =
            SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), null) }

        private fun send(connection: HttpsURLConnection, body: Any?) {
            if (body == null) return
            val data = Json.write(body).toByteArray()
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setFixedLengthStreamingMode(data.size)
            connection.outputStream.use { it.write(data) }
        }

        private fun answer(connection: HttpsURLConnection): Map<String, Any?> {
            val status = connection.responseCode
            val stream = if (status < 400) connection.inputStream else connection.errorStream
            val text = stream?.use { it.readBytes().decodeToString() } ?: ""
            val data = try {
                Json.readObject(text)
            } catch (e: IllegalArgumentException) {
                throw IOException("unexpected answer ($status)", e)
            }
            if (status >= 400) throw ApiException(status, data["error"]?.toString() ?: "error $status")
            return data
        }
    }
}

/** Accepts exactly one certificate; without a fingerprint, only records it. */
private class PinnedTrust(private val expected: String?) : X509TrustManager {
    @Volatile var seen: String? = null

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val found = hex(MessageDigest.getInstance("SHA-256").digest(chain[0].encoded))
        seen = found
        if (expected != null && found != expected) throw CertificateException("unknown server")
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
        throw CertificateException("not a server")

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
