package dev.grey.quire.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.ZoneOffset

class SidecarTest {
    private val utc = ZoneOffset.UTC
    private val day = 86_400_000L
    private val sixAm = 6 * 3_600_000L

    private fun session(id: Long, startedAt: Long, activeMs: Long, wordsRead: Long, readingMs: Long = wordsRead * 240) =
        ReadingSession(id, 1, startedAt, startedAt + activeMs, activeMs, readingMs, wordsRead, 0, 2)

    private val book = Book(id = 1, title = "Book", author = null, fileName = "1.epub", coverFile = null, chapterCount = 10, addedAt = 0)

    @Test
    fun jsonRoundTrips() {
        val sidecar = Sidecar(SavedPosition(3, 40, -12, 0.25f, 1234), listOf(session(0, sixAm, 60_000, 250).copy(bookId = 0)))
        assertEquals(sidecar, parseSidecar(sidecar.toJson()))
        assertEquals(Sidecar(null, emptyList()), parseSidecar(Sidecar(null, emptyList()).toJson()))
        assertNull(parseSidecar("""{"version":2}"""))
    }

    @Test
    fun sidecarHoldsOneRowPerReadingDay() {
        val sessions = listOf(session(1, sixAm, 1_000, 10), session(2, sixAm + 3_600_000, 2_000, 20), session(3, day + sixAm, 5_000, 50))
        val sidecar = sidecarOf(book.copy(lastReadAt = 9), sessions, utc)
        assertEquals(listOf(3_000L, 5_000L), sidecar.days.map { it.activeMs })
        assertEquals(listOf(30L, 50L), sidecar.days.map { it.wordsRead })
        assertEquals(SavedPosition(0, 0, 0, 0f, 9), sidecar.position)
        assertNull(sidecarOf(book, sessions, utc).position)
    }

    @Test
    fun newerPositionWins() {
        val remote = SavedPosition(4, 10, 5, 0.5f, 200)
        assertEquals(remote, adoptedPosition(book, remote))
        assertEquals(remote, adoptedPosition(book.copy(lastReadAt = 100), remote))
        assertNull(adoptedPosition(book.copy(lastReadAt = 200), remote))
        assertNull(adoptedPosition(book.copy(lastReadAt = 300), remote))
        assertEquals(SavedPosition(9, 0, 0, 0.5f, 200), adoptedPosition(book, remote.copy(chapterIndex = 20)))
    }

    @Test
    fun daysMergeByLargestCountsAndRepeatSyncsChangeNothing() {
        val local = listOf(session(1, sixAm, 10_000, 100), session(2, 2 * day + sixAm, 9_000, 90))
        val remote = listOf(session(0, sixAm + 60_000, 20_000, 300), session(0, day + sixAm, 5_000, 50), session(0, 2 * day + sixAm, 1_000, 10))
        val merge = mergeDays(local, remote, utc)
        assertEquals(emptyList<ReadingSession>(), merge.deletes)
        assertEquals(
            listOf(1L to 20_000L, 0L to 5_000L),
            merge.upserts.map { it.id to it.activeMs },
        )
        assertEquals(listOf(300L, 50L), merge.upserts.map { it.wordsRead })
        val synced = listOf(merge.upserts[0], merge.upserts[1].copy(id = 3), local[1])
        assertEquals(DayMerge(emptyList(), emptyList()), mergeDays(synced, remote, utc))
    }

    @Test
    fun mergeCollapsesSessionsFromBeforeReadingDays() {
        val local = listOf(session(1, sixAm, 1_000, 10), session(2, sixAm + 60_000, 2_000, 20))
        val merge = mergeDays(local, listOf(session(0, sixAm, 4_000, 40)), utc)
        assertEquals(listOf(local[0]), merge.deletes)
        assertEquals(listOf(2L to 40L), merge.upserts.map { it.id to it.wordsRead })
    }

    @Test
    fun nestedBooksGetDistinctSidecars() {
        assertEquals("a%2Fb.epub.json", sidecarName("a/b.epub"))
        assertEquals("a%252Fb.epub.json", sidecarName("a%2Fb.epub"))
    }
}
