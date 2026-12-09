package dev.grey.quire.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderSyncTest {
    private fun file(name: String, modified: Long = 1, size: Long = 100) = SourceFile("tree/document/$name", name, modified, size)

    private fun book(id: Long, source: SourceFile) = Book(
        id = id,
        title = source.path,
        author = null,
        fileName = "$id.epub",
        coverFile = null,
        chapterCount = 10,
        addedAt = 0,
        sourceUri = source.uri,
        sourceModifiedAt = source.modifiedAt,
        sourceSize = source.size,
    )

    @Test
    fun newFilesAreAdded() {
        val a = file("a.epub")
        assertEquals(SyncPlan(listOf(a), emptyList(), emptyList()), planSync(listOf(a), emptyList()))
    }

    @Test
    fun unchangedFilesAreLeftAlone() {
        val a = file("a.epub")
        assertEquals(SyncPlan(emptyList(), emptyList(), emptyList()), planSync(listOf(a), listOf(book(1, a))))
    }

    @Test
    fun changedTimeOrSizeIsAnUpdate() {
        val a = file("a.epub")
        val b = file("b.epub")
        val books = listOf(book(1, a), book(2, b))
        val newerA = a.copy(modifiedAt = 2)
        val biggerB = b.copy(size = 200)
        assertEquals(listOf(books[0] to newerA, books[1] to biggerB), planSync(listOf(newerA, biggerB), books).updated)
    }

    @Test
    fun missingFilesAreRemoved() {
        val a = file("a.epub")
        val b = file("b.epub")
        val books = listOf(book(1, a), book(2, b))
        assertEquals(SyncPlan(emptyList(), emptyList(), listOf(books[1])), planSync(listOf(a), books))
    }

    @Test
    fun failedScanChangesNothing() {
        val books = listOf(book(1, file("a.epub")))
        assertEquals(SyncPlan(emptyList(), emptyList(), emptyList()), planSync(null, books))
    }

    @Test
    fun epubsMatchByMimeOrSuffix() {
        assertTrue(isEpub("Book.EPUB", "application/octet-stream"))
        assertTrue(isEpub("book", "application/epub+zip"))
        assertEquals(false, isEpub("notes.pdf", "application/pdf"))
    }

    @Test
    fun updateKeepsIdentityAndReadingState() {
        val old = book(7, file("a.epub")).copy(
            title = "Renamed",
            chapterIndex = 4,
            blockIndex = 12,
            scrollOffset = 30,
            progress = 0.5f,
            addedAt = 5,
            lastReadAt = 9,
            totalWords = 1000,
        )
        val fresh = Book(title = "Serial", author = "Author", fileName = "new.epub", coverFile = "new", chapterCount = 20, addedAt = 99)
        val updated = old.updatedFrom(fresh, oldBytes = 1000, newBytes = 2000)
        assertEquals(
            fresh.copy(
                id = 7, title = "Renamed", chapterIndex = 4, blockIndex = 12, scrollOffset = 30,
                progress = 0.25f, addedAt = 5, lastReadAt = 9,
            ),
            updated,
        )
    }

    @Test
    fun updateClampsPositionPastTheLastChapter() {
        val old = book(7, file("a.epub")).copy(chapterIndex = 9, blockIndex = 12, scrollOffset = 30, progress = 0.9f)
        val fresh = Book(title = "Short", author = null, fileName = "new.epub", coverFile = null, chapterCount = 3, addedAt = 0)
        val updated = old.updatedFrom(fresh, oldBytes = 1000, newBytes = 300)
        assertEquals(2, updated.chapterIndex)
        assertEquals(0, updated.blockIndex)
        assertEquals(0, updated.scrollOffset)
        assertEquals(1f, updated.progress)
    }
}
