package dev.grey.quire.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.DigestOutputStream
import java.security.MessageDigest

/** [reason] is the server's own explanation, when it gave one. */
class ServerException(val code: Int, val reason: String?) : IOException(reason ?: "Server answered $code")

/** [stateUpdatedAt] changes whenever this account's reading state for the book does on the server. */
data class ServerBook(
    val id: String,
    val filename: String,
    val folder: String?,
    val title: String?,
    val author: String?,
    val epubHash: String,
    val coverHash: String?,
    val updatedAt: Long,
    val stateUpdatedAt: Long?,
)

/** One reader of a server book. [progress] is the fraction of the book read. */
data class ServerReader(val name: String, val chapterIndex: Int?, val progress: Double?, val activeMs: Long, val wpm: Double?)

data class ServerUser(val id: Long, val name: String, val isAdmin: Boolean)

/** A book's reading state on the server, stamped like [ServerBook.stateUpdatedAt]. */
data class ServerState(val sidecar: Sidecar?, val updatedAt: Long?)

/** Blocking client for quire-server, so calls belong on [kotlinx.coroutines.Dispatchers.IO]. */
class ServerClient(url: String, private val token: String? = null) {
    private val base = url.trim().trimEnd('/')

    fun login(name: String, password: String): ServerAccount =
        session(post("auth/login", JSONObject().put("name", name).put("password", password)))

    fun me() = user(JSONObject(text("me")))

    /** Ends this device's session. */
    fun logout() {
        post("auth/logout")
    }

    /** Also signs out this account's other devices. */
    fun changePassword(currentPassword: String, newPassword: String) {
        post("auth/password", JSONObject().put("currentPassword", currentPassword).put("newPassword", newPassword))
    }

    fun books(): List<ServerBook> = JSONObject(text("books")).getJSONArray("books").objects().map {
        ServerBook(
            id = it.getString("id"),
            filename = it.getString("filename"),
            folder = it.stringOrNull("folder"),
            title = it.stringOrNull("title"),
            author = it.stringOrNull("author"),
            epubHash = it.getString("epubHash"),
            coverHash = it.stringOrNull("coverHash"),
            updatedAt = it.getLong("updatedAt"),
            stateUpdatedAt = it.longOrNull("stateUpdatedAt"),
        )
    }

    fun cover(id: String, to: File) = request("books/$id/cover") { save(it, to) }

    /** Streams the EPUB to [to] and returns its SHA-256, which is how the server's epubHash identifies it. */
    fun download(id: String, to: File): String = request("books/$id/file") { connection ->
        val digest = MessageDigest.getInstance("SHA-256")
        connection.inputStream.use { input -> DigestOutputStream(to.outputStream(), digest).use(input::copyTo) }
        digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun state(id: String) = serverState(text("books/$id/state"))

    /** Sends this device's state and returns the server's merge of every device's. */
    fun putState(id: String, json: String) = serverState(request("books/$id/state", "PUT", json, ::read))

    private fun serverState(json: String) = ServerState(parseSidecar(json), JSONObject(json).longOrNull("updatedAt"))

    fun readers(id: String): List<ServerReader> = JSONObject(text("books/$id/stats")).getJSONArray("users").objects().map {
        ServerReader(
            name = it.getString("name"),
            chapterIndex = if (it.isNull("chapterIndex")) null else it.getInt("chapterIndex"),
            progress = if (it.isNull("progress")) null else it.getDouble("progress"),
            activeMs = it.getLong("totalActiveMs"),
            wpm = if (it.isNull("wpm")) null else it.getDouble("wpm"),
        )
    }

    /** Everyone with an account, which only admins may see. */
    fun users() = JSONObject(text("admin/users")).getJSONArray("users").objects().map(::user)

    fun createUser(name: String, password: String) {
        post("admin/users", JSONObject().put("name", name).put("password", password))
    }

    /** Sets [id]'s password and signs them out everywhere. */
    fun resetPassword(id: Long, password: String) {
        post("admin/users/$id/reset-password", JSONObject().put("password", password))
    }

    fun deleteUser(id: Long) {
        request("admin/users/$id", "DELETE") {}
    }

    private fun user(it: JSONObject) = ServerUser(it.getLong("id"), it.getString("name"), it.getBoolean("isAdmin"))

    private fun session(json: String) = JSONObject(json).let {
        ServerAccount(base, it.getString("token"), it.getString("name"), it.getBoolean("isAdmin"))
    }

    private fun post(path: String, body: JSONObject? = null) = request(path, "POST", body?.toString(), ::read)

    private fun text(path: String) = request(path, read = ::read)

    private fun read(connection: HttpURLConnection) = connection.inputStream.reader().use { it.readText() }

    private fun save(connection: HttpURLConnection, to: File) = connection.inputStream.use { input -> to.outputStream().use(input::copyTo) }

    private fun <T> request(path: String, method: String = "GET", body: String? = null, read: (HttpURLConnection) -> T): T {
        val connection = URL("$base/$path").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
            connection.requestMethod = method
            token?.let { connection.setRequestProperty("Authorization", "Bearer $it") }
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                // Only quire-server answers in plain text, so proxy error pages are never shown.
                val reason = connection.errorStream?.takeIf { connection.contentType.orEmpty().startsWith("text/plain") }
                    ?.reader()?.use { it.readText() }?.takeIf { it.isNotBlank() }
                throw ServerException(code, reason)
            }
            return read(connection)
        } finally {
            connection.disconnect()
        }
    }
}

private fun JSONArray.objects() = List(length()) { getJSONObject(it) }

private fun JSONObject.stringOrNull(name: String) = if (isNull(name)) null else getString(name)

private fun JSONObject.longOrNull(name: String) = if (isNull(name)) null else getLong(name)
