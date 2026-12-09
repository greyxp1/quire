package dev.grey.quire.data

import dev.grey.quire.stats.readingDay
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId

const val SIDECAR_DIR = ".quire"
private const val SIDECAR_VERSION = 1

/** Where reading stopped. [updatedAt] is the book's lastReadAt, which decides which device's position wins. */
data class SavedPosition(val chapterIndex: Int, val blockIndex: Int, val offset: Int, val progress: Float, val updatedAt: Long)

/**
 * A book's reading state as kept in `.quire` inside its watched folder, so devices sharing the folder
 * continue each other's reading. [days] hold one row per reading day with zero ids.
 */
data class Sidecar(val position: SavedPosition?, val days: List<ReadingSession>)

/** Escaping slashes keeps books from different subfolders out of each other's sidecar. */
fun sidecarName(path: String) = path.replace("%", "%25").replace("/", "%2F") + ".json"

fun sidecarOf(book: Book, sessions: List<ReadingSession>, zone: ZoneId = ZoneId.systemDefault()) = Sidecar(
    book.lastReadAt?.let { SavedPosition(book.chapterIndex, book.blockIndex, book.scrollOffset, book.progress, it) },
    readingDays(sessions, zone).values.map { it.copy(id = 0, bookId = 0) },
)

fun Sidecar.toJson(): String = JSONObject()
    .put("version", SIDECAR_VERSION)
    .put(
        "position",
        position?.let {
            JSONObject()
                .put("chapterIndex", it.chapterIndex)
                .put("blockIndex", it.blockIndex)
                .put("offset", it.offset)
                .put("progress", it.progress.toDouble())
                .put("updatedAt", it.updatedAt)
        },
    )
    .put(
        "days",
        JSONArray(
            days.map {
                JSONObject()
                    .put("startedAt", it.startedAt)
                    .put("endedAt", it.endedAt)
                    .put("activeMs", it.activeMs)
                    .put("readingMs", it.readingMs)
                    .put("wordsRead", it.wordsRead)
                    .put("startChapter", it.startChapter)
                    .put("endChapter", it.endChapter)
            },
        ),
    )
    .toString()

/** Null for sidecars written by a newer, incompatible version. */
fun parseSidecar(json: String): Sidecar? {
    val root = JSONObject(json)
    if (root.optInt("version") != SIDECAR_VERSION) return null
    val position = root.optJSONObject("position")?.let {
        SavedPosition(it.getInt("chapterIndex"), it.getInt("blockIndex"), it.getInt("offset"), it.getDouble("progress").toFloat(), it.getLong("updatedAt"))
    }
    val days = root.optJSONArray("days") ?: JSONArray()
    return Sidecar(
        position,
        List(days.length()) { i ->
            val d = days.getJSONObject(i)
            ReadingSession(
                bookId = 0,
                startedAt = d.getLong("startedAt"),
                endedAt = d.getLong("endedAt"),
                activeMs = d.getLong("activeMs"),
                readingMs = d.getLong("readingMs"),
                wordsRead = d.getLong("wordsRead"),
                startChapter = d.getInt("startChapter"),
                endChapter = d.getInt("endChapter"),
            )
        },
    )
}

/** The sidecar's position when it is newer than [book]'s, moved to the last chapter if this copy has fewer. */
fun adoptedPosition(book: Book, remote: SavedPosition?): SavedPosition? {
    if (remote == null || (book.lastReadAt ?: Long.MIN_VALUE) >= remote.updatedAt) return null
    return if (remote.chapterIndex < book.chapterCount) remote else remote.copy(chapterIndex = book.chapterCount - 1, blockIndex = 0, offset = 0)
}

data class DayMerge(val upserts: List<ReadingSession>, val deletes: List<ReadingSession>)

/**
 * Merges [remote] reading days into [local] rows. A day read on several devices keeps its largest
 * counts, since each device continues from the totals it last synced, so syncing again changes
 * nothing. A changed day collapses older per-session rows into its latest one.
 */
fun mergeDays(local: List<ReadingSession>, remote: List<ReadingSession>, zone: ZoneId = ZoneId.systemDefault()): DayMerge {
    val byDay = local.groupBy { readingDay(it.startedAt, zone) }
    val upserts = mutableListOf<ReadingSession>()
    val deletes = mutableListOf<ReadingSession>()
    for ((day, theirs) in readingDays(remote, zone)) {
        val rows = byDay[day].orEmpty()
        val ours = rows.reduceOrNull(::sum)
        val merged = ours?.let { larger(it, theirs) } ?: theirs
        if (merged == ours) continue
        val keep = rows.maxByOrNull { it.endedAt }
        upserts += merged.copy(id = keep?.id ?: 0)
        deletes += rows - setOfNotNull(keep)
    }
    return DayMerge(upserts, deletes)
}

/** One row per reading day, adding up rows written before sessions were merged into days. */
private fun readingDays(sessions: List<ReadingSession>, zone: ZoneId) =
    sessions.groupBy { readingDay(it.startedAt, zone) }.mapValues { (_, rows) -> rows.reduce(::sum) }

private fun span(a: ReadingSession, b: ReadingSession) = a.copy(
    startedAt = minOf(a.startedAt, b.startedAt),
    endedAt = maxOf(a.endedAt, b.endedAt),
    startChapter = if (b.startedAt < a.startedAt) b.startChapter else a.startChapter,
    endChapter = if (b.endedAt > a.endedAt) b.endChapter else a.endChapter,
)

private fun sum(a: ReadingSession, b: ReadingSession) =
    span(a, b).copy(activeMs = a.activeMs + b.activeMs, readingMs = a.readingMs + b.readingMs, wordsRead = a.wordsRead + b.wordsRead)

// Words and reading time stay paired so speed estimates never mix two devices' counts.
private fun larger(a: ReadingSession, b: ReadingSession): ReadingSession {
    val reading = if (b.wordsRead > a.wordsRead) b else a
    return span(a, b).copy(activeMs = maxOf(a.activeMs, b.activeMs), readingMs = reading.readingMs, wordsRead = reading.wordsRead)
}
