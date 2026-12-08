package dev.grey.quire.data

import android.content.Context
import android.net.Uri
import android.os.Process
import android.provider.OpenableColumns
import dev.grey.quire.epub.countWords
import dev.grey.quire.epub.entryStream
import dev.grey.quire.epub.readPackage
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.zip.ZipFile

class BookRepository(private val context: Context, val dao: BookDao) {
    private val booksDir = File(context.filesDir, "books").apply { mkdirs() }
    private val coversDir = File(context.filesDir, "covers").apply { mkdirs() }

    // Word counting must never compete with reading, so it runs on one background-priority thread.
    private val indexer = CoroutineScope(
        SupervisorJob() + Executors.newSingleThreadExecutor { task ->
            Thread({
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                task.run()
            }, "quire-indexer")
        }.asCoroutineDispatcher() +
            // A book deleted mid-index just stops being counted.
            CoroutineExceptionHandler { _, _ -> },
    )

    val books = dao.books()

    fun bookFile(book: Book) = File(booksDir, book.fileName)

    /** Copies the EPUB into app storage and records its package metadata without touching chapter content. */
    suspend fun import(uri: Uri): Long = withContext(Dispatchers.IO) {
        val name = "${UUID.randomUUID()}.epub"
        val file = File(booksDir, name)
        try {
            context.contentResolver.openInputStream(uri)?.use { input -> file.outputStream().use(input::copyTo) }
                ?: error("Could not open the file")
            val (book, chapters, toc) = ZipFile(file).use { zip ->
                val pkg = readPackage(zip)
                require(pkg.spine.isNotEmpty()) { "This EPUB has no readable chapters" }
                val cover = pkg.coverHref?.let { href ->
                    zip.entryStream(href)?.use { input ->
                        val coverFile = File(coversDir, name.substringBeforeLast('.'))
                        coverFile.outputStream().use(input::copyTo)
                        coverFile.name
                    }
                }
                val titles = pkg.chapterTitles()
                Triple(
                    Book(
                        title = pkg.title ?: displayName(uri)?.substringBeforeLast('.') ?: "Untitled",
                        author = pkg.author,
                        fileName = name,
                        coverFile = cover,
                        chapterCount = pkg.spine.size,
                        addedAt = System.currentTimeMillis(),
                    ),
                    pkg.spine.mapIndexed { i, item -> Chapter(0, i, item.href, titles[i], item.byteSize) },
                    pkg.toc.mapIndexed { i, item -> TocEntry(0, i, item.title, item.depth, item.chapterIndex, item.fragment) },
                )
            }
            dao.insertBook(book, chapters, toc).also(::index)
        } catch (e: Throwable) {
            file.delete()
            File(coversDir, name.substringBeforeLast('.')).delete()
            throw e
        }
    }

    fun coverFile(book: Book) = book.coverFile?.let { File(coversDir, it) }

    suspend fun rename(id: Long, title: String) = dao.rename(id, title)

    suspend fun delete(book: Book) = withContext(Dispatchers.IO) {
        dao.delete(book.id)
        bookFile(book).delete()
        coverFile(book)?.delete()
    }

    /** Resumes word counting for any book whose import finished before indexing did. */
    fun resumeIndexing() {
        indexer.launch { dao.unindexedBooks().forEach(::index) }
    }

    private fun index(bookId: Long) {
        indexer.launch {
            val book = dao.book(bookId) ?: return@launch
            val pending = dao.unindexedChapters(bookId)
            ZipFile(bookFile(book)).use { zip ->
                pending.chunked(32).forEach { batch ->
                    val counts = batch.map { (index, href) -> index to (zip.entryStream(href)?.use(::countWords) ?: 0) }
                    dao.setWordCounts(bookId, counts)
                }
            }
            dao.finishIndexing(bookId)
        }
    }

    private fun displayName(uri: Uri): String? =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
}
