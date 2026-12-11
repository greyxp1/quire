package dev.grey.quire.dictionary

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.text.Html
import android.util.LruCache
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class OnlineSenseGroup(val pos: String, val senses: List<Sense>)

private const val USER_AGENT = "Quire/1.0 (https://github.com/greyxp1/quire)"
private const val TIMEOUT_MS = 8_000
private val thumbCache = LruCache<String, Bitmap>(32)

/** Fetches English definitions from Wiktionary's public REST API when offline WordNet has no entry. */
fun lookupWiktionary(word: String): List<OnlineSenseGroup> {
    val encoded = URLEncoder.encode(word, "UTF-8").replace("+", "%20")
    val json = fetchText("https://en.wiktionary.org/api/rest_v1/page/definition/$encoded") ?: return emptyList()
    val entries = JSONObject(json).optJSONArray("en") ?: return emptyList()
    return buildList {
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            val pos = entry.optString("partOfSpeech").trim().ifEmpty { continue }
            val defs = entry.optJSONArray("definitions") ?: continue
            val senses = buildList {
                for (j in 0 until defs.length()) {
                    val item = defs.optJSONObject(j) ?: continue
                    val def = stripHtml(item.optString("definition"))
                    if (def.isEmpty()) continue
                    val examples = item.optJSONArray("examples")
                    val example = examples?.optString(0)?.let(::stripHtml)?.ifEmpty { null }
                    add(Sense(def, example, emptyList()))
                }
            }
            if (senses.isNotEmpty()) add(OnlineSenseGroup(pos, senses))
        }
    }
}

/** Fetches a Wikipedia summary thumbnail for [word] when available (skipping disambiguation pages). */
fun lookupThumbnail(word: String): Bitmap? {
    thumbCache[word]?.let { return it }
    val encoded = URLEncoder.encode(word, "UTF-8").replace("+", "%20")
    val json = fetchText("https://en.wikipedia.org/api/rest_v1/page/summary/$encoded") ?: return null
    val root = JSONObject(json)
    if (root.optString("type") == "disambiguation") return null
    val url = root.optJSONObject("thumbnail")?.optString("source")?.takeIf { it.startsWith("https://") } ?: return null
    val bytes = fetchBytes(url) ?: return null
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.also { thumbCache.put(word, it) }
}

private fun stripHtml(raw: String): String =
    Html.fromHtml(raw, Html.FROM_HTML_MODE_COMPACT).toString().replace(Regex("\\s+"), " ").trim()

private fun fetchText(url: String): String? = fetchBytes(url)?.toString(Charsets.UTF_8)

private fun fetchBytes(url: String): ByteArray? = runCatching {
    val conn = (URL(url).openConnection() as HttpURLConnection).apply {
        connectTimeout = TIMEOUT_MS
        readTimeout = TIMEOUT_MS
        setRequestProperty("User-Agent", USER_AGENT)
    }
    try {
        if (conn.responseCode !in 200..299) null else conn.inputStream.use { it.readBytes() }
    } finally {
        conn.disconnect()
    }
}.getOrNull()
