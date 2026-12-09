package dev.grey.quire.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestOutputStream
import java.security.MessageDigest

class ServerException(val code: Int) : IOException("Server answered $code")

data class ServerBook(
    val id: String,
    val filename: String,
    val title: String?,
    val author: String?,
    val epubHash: String,
    val coverHash: String?,
    val updatedAt: Long,
)

/** One reader of a server book. [progress] is the fraction of the book read. */
data class ServerReader(val name: String, val chapterIndex: Int?, val progress: Double?, val activeMs: Long, val wpm: Double?)

/** Blocking client for quire-server, so calls belong on [kotlinx.coroutines.Dispatchers.IO]. */
class ServerClient(url: String, private val token: String) {
    private val base = url.trim().trimEnd('/')

    /** The name of the user this token belongs to. */
    fun me(): String = JSONObject(text("me")).getString("name")

    fun books(): List<ServerBook> = JSONObject(text("books")).getJSONArray("books").objects().map {
        ServerBook(
            id = it.getString("id"),
            filename = it.getString("filename"),
            title = it.stringOrNull("title"),
            author = it.stringOrNull("author"),
            epubHash = it.getString("epubHash"),
            coverHash = it.stringOrNull("coverHash"),
            updatedAt = it.getLong("updatedAt"),
        )
    }

    fun cover(id: String, to: File) = request("books/$id/cover") { save(it, to) }

    /** Streams the EPUB to [to] and returns its SHA-256, which is how the server's epubHash identifies it. */
    fun download(id: String, to: File): String = request("books/$id/file") { connection ->
        val digest = MessageDigest.getInstance("SHA-256")
        connection.inputStream.use { input -> DigestOutputStream(to.outputStream(), digest).use(input::copyTo) }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun state(id: String): Sidecar? = parseSidecar(text("books/$id/state"))

    /** Sends this device's state and returns the server's merge of every device's. */
    fun putState(id: String, json: String): Sidecar? = parseSidecar(request("books/$id/state", json) { it.inputStream.reader().use { r -> r.readText() } })

    fun readers(id: String): List<ServerReader> = JSONObject(text("books/$id/stats")).getJSONArray("users").objects().map {
        ServerReader(
            name = it.getString("name"),
            chapterIndex = if (it.isNull("chapterIndex")) null else it.getInt("chapterIndex"),
            progress = if (it.isNull("progress")) null else it.getDouble("progress"),
            activeMs = it.getLong("totalActiveMs"),
            wpm = if (it.isNull("wpm")) null else it.getDouble("wpm"),
        )
    }

    private fun text(path: String) = request(path) { it.inputStream.reader().use { r -> r.readText() } }

    private fun save(connection: HttpURLConnection, to: File) = connection.inputStream.use { input -> to.outputStream().use(input::copyTo) }

    /** Sends [body] with PUT when given. */
    private fun <T> request(path: String, body: String? = null, read: (HttpURLConnection) -> T): T {
        val connection = URL("$base/$path").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                connection.requestMethod = "PUT"
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = connection.responseCode
            if (code !in 200..299) throw ServerException(code)
            return read(connection)
        } finally {
            connection.disconnect()
        }
    }
}

private fun JSONArray.objects() = List(length()) { getJSONObject(it) }

private fun JSONObject.stringOrNull(name: String) = if (isNull(name)) null else getString(name)
