package dev.grey.quire.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import dev.grey.quire.epub.countWords
import dev.grey.quire.epub.entryStream
import dev.grey.quire.epub.readPackage
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile

class BookRepository(private val context: Context, val dao: BookDao, private val settings: SettingsStore, private val scope: CoroutineScope) {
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

    // Shared by readers and sidecar merges so a reader that opens after a write sees the reading day it left.
    val sessionWrites = Mutex()

    private val syncLock = Mutex()
    private val syncRequests = AtomicLong()
    private var syncedThrough = 0L

    // Broken files are skipped until they change instead of being copied on every sync.
    private val failed = HashSet<SourceFile>()

    // Sidecars already merged, by document URI and last modified time.
    private val mergedSidecars = HashMap<String, Long>()
    private val sidecarWrites = Mutex()

    // Each watched book's path below its folder, from the last scan.
    private val paths = ConcurrentHashMap<String, String>()

    private val _syncing = MutableStateFlow(false)

    /** True while a folder sync is importing or updating books. */
    val syncing = _syncing.asStateFlow()

    val books = dao.books()
    val folders = settings.folders

    fun bookFile(book: Book) = File(booksDir, book.fileName)

    fun coverFile(book: Book) = book.coverFile?.let { File(coversDir, it) }

    suspend fun import(uri: Uri): Long = copyAndParse(uri, { context.displayName(uri) }) { book, chapters, toc ->
        dao.insertBook(book, chapters, toc)
    }.also(::index)

    /**
     * Copies the EPUB into app storage, since ZipFile needs random access, and reads its package metadata
     * without touching chapter content. The copy is removed if parsing or [store] fails.
     */
    private suspend fun <T> copyAndParse(
        uri: Uri,
        name: () -> String?,
        store: suspend (Book, List<Chapter>, List<TocEntry>) -> T,
    ): T = withContext(Dispatchers.IO) {
        val fileName = "${UUID.randomUUID()}.epub"
        val file = File(booksDir, fileName)
        val coverFile = File(coversDir, fileName.substringBeforeLast('.'))
        try {
            context.contentResolver.openInputStream(uri)?.use { input -> file.outputStream().use(input::copyTo) }
                ?: error("Could not open the file")
            ZipFile(file).use { zip ->
                val pkg = readPackage(zip)
                require(pkg.spine.isNotEmpty()) { "This EPUB has no readable chapters" }
                val cover = pkg.coverHref?.let { href ->
                    zip.entryStream(href)?.use { input ->
                        coverFile.outputStream().use(input::copyTo)
                        coverFile.name
                    }
                }
                val titles = pkg.chapterTitles()
                store(
                    Book(
                        title = pkg.title ?: name()?.substringBeforeLast('.') ?: "Untitled",
                        author = pkg.author,
                        fileName = fileName,
                        coverFile = cover,
                        chapterCount = pkg.spine.size,
                        addedAt = System.currentTimeMillis(),
                    ),
                    pkg.spine.mapIndexed { i, item -> Chapter(0, i, item.href, titles[i], item.byteSize) },
                    pkg.toc.mapIndexed { i, item -> TocEntry(0, i, item.title, item.depth, item.chapterIndex, item.fragment) },
                )
            }
        } catch (e: Throwable) {
            file.delete()
            coverFile.delete()
            throw e
        }
    }

    suspend fun delete(book: Book) = withContext(Dispatchers.IO) {
        dao.delete(book.id)
        deleteFiles(book)
    }

    private fun deleteFiles(book: Book) {
        bookFile(book).delete()
        coverFile(book)?.delete()
    }

    /** Watches [uri], or regains write access to a watched folder picked again. */
    suspend fun addFolder(uri: Uri) {
        val resolver = context.contentResolver
        try {
            resolver.takePersistableUriPermission(uri, READ_WRITE)
        } catch (_: SecurityException) {
            // Read-only providers still work as book sources without sidecars.
            resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        settings.setFolders { it + uri.toString() }
        sync()
    }

    /** Stops watching [folder]. Books already imported from it stay in the library. */
    suspend fun removeFolder(folder: String) {
        settings.setFolders { it - folder }
        runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(folder), READ_WRITE) }
    }

    /** False for folders added before sidecars, which only granted reading. */
    fun canWrite(folder: String) = context.contentResolver.persistedUriPermissions.any { it.uri.toString() == folder && it.isWritePermission }

    suspend fun folderName(folder: String): String = withContext(Dispatchers.IO) {
        val tree = Uri.parse(folder)
        val id = DocumentsContract.getTreeDocumentId(tree)
        runCatching {
            context.contentResolver.query(
                DocumentsContract.buildDocumentUriUsingTree(tree, id),
                arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null,
            )?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: id.substringAfter(':')
    }

    /**
     * Brings the library in line with the watched folders. Calls made while a sync runs share the next
     * one, so a burst of resumes and refreshes scans once more at most. Syncs run in the app scope so leaving the
     * library never cuts an import short.
     */
    suspend fun sync() {
        val ticket = syncRequests.incrementAndGet()
        scope.launch {
            syncLock.withLock {
                if (syncedThrough >= ticket) return@withLock
                val start = syncRequests.get()
                try {
                    syncFolders()
                } finally {
                    _syncing.value = false
                }
                syncedThrough = start
            }
        }.join()
    }

    private suspend fun syncFolders() {
        val sourced = dao.sourcedBooks()
        for (folder in settings.folders.value) {
            val tree = Uri.parse(folder)
            val prefix = "$folder/document/"
            val scan = scan(tree)
            val plan = planSync(scan?.books, sourced.filter { it.sourceUri!!.startsWith(prefix) })
            plan.removed.forEach { delete(it) }
            val work = plan.added.map { null to it } + plan.updated
            for ((book, file) in work) {
                if (file in failed) continue
                _syncing.value = true
                runCatching { importSource(file, book) }.onFailure { failed += file }
            }
            scan?.let { mergeSidecars(it) }
        }
    }

    /** Adopts newer positions and reading days from sidecars that changed since they were last merged. */
    private suspend fun mergeSidecars(scan: FolderScan) {
        val changed = scan.books.mapNotNull { file ->
            scan.sidecars[sidecarName(file.path)]?.takeIf { mergedSidecars[it.uri] != it.modifiedAt }?.let { file to it }
        }
        if (changed.isEmpty()) return
        val books = dao.sourcedBooks().associateBy { it.sourceUri }
        for ((file, sidecar) in changed) {
            val book = books[file.uri] ?: continue
            runCatching {
                val json = context.contentResolver.openInputStream(Uri.parse(sidecar.uri))!!.use { it.reader().readText() }
                val remote = parseSidecar(json) ?: return@runCatching
                adoptedPosition(book, remote.position)?.let {
                    dao.savePosition(book.id, it.chapterIndex, it.blockIndex, it.offset, it.progress, it.updatedAt)
                }
                sessionWrites.withLock {
                    val merge = mergeDays(dao.allSessions(book.id), remote.days)
                    dao.apply(merge.copy(upserts = merge.upserts.map { it.copy(bookId = book.id) }))
                }
                mergedSidecars[sidecar.uri] = sidecar.modifiedAt
            }
        }
    }

    /**
     * Saves [bookId]'s position and reading days to its folder's sidecar when the folder allows writing.
     * Sidecars are found by name, so an existing one is overwritten rather than duplicated.
     */
    suspend fun writeSidecar(bookId: Long) = withContext(Dispatchers.IO) {
        val book = dao.book(bookId) ?: return@withContext
        val source = book.sourceUri ?: return@withContext
        val folder = folders.value.firstOrNull { source.startsWith("$it/document/") && canWrite(it) } ?: return@withContext
        val tree = Uri.parse(folder)
        // A reader restored after the process died can close before any sync has run.
        val path = paths[source] ?: scan(tree).let { paths[source] } ?: return@withContext
        val json = sidecarOf(book, sessionWrites.withLock { dao.allSessions(bookId) }).toJson()
        val resolver = context.contentResolver
        runCatching {
            sidecarWrites.withLock {
                val root = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                val dir = child(tree, root, SIDECAR_DIR) ?: DocumentsContract.createDocument(resolver, root, Document.MIME_TYPE_DIR, SIDECAR_DIR)!!
                // Providers only append an extension when the name lacks one matching the type, so ".json" names stay as given.
                val name = sidecarName(path)
                val file = child(tree, dir, name) ?: DocumentsContract.createDocument(resolver, dir, "application/json", name)!!
                resolver.openOutputStream(file, "wt")!!.use { it.write(json.toByteArray()) }
            }
        }
    }

    private fun child(tree: Uri, parent: Uri, name: String): Uri? {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, DocumentsContract.getDocumentId(parent))
        return context.contentResolver.query(children, arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { c ->
            while (c.moveToNext()) if (c.getString(1) == name) return DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0))
            null
        }
    }

    /** Imports [file] as a new book, or replaces [existing]'s content when the file changed. */
    private suspend fun importSource(file: SourceFile, existing: Book?) {
        val id = copyAndParse(Uri.parse(file.uri), { file.path.substringAfterLast('/') }) { book, chapters, toc ->
            val fresh = book.copy(sourceUri = file.uri, sourceModifiedAt = file.modifiedAt, sourceSize = file.size)
            if (existing == null) {
                dao.insertBook(fresh, chapters, toc)
            } else {
                val old = dao.replaceBook(existing.id, fresh, chapters, toc) ?: error("Book was deleted")
                deleteFiles(old)
                existing.id
            }
        }
        index(id)
    }

    /**
     * Lists every EPUB and sidecar under [tree], skipping other hidden folders, or returns null when any
     * directory cannot be read so a revoked folder never looks empty.
     */
    private fun scan(tree: Uri): FolderScan? = runCatching {
        val books = mutableListOf<SourceFile>()
        val sidecars = HashMap<String, SourceFile>()
        // Pairs of document id and path below the tree, with the tree itself at "".
        val dirs = ArrayDeque(listOf(DocumentsContract.getTreeDocumentId(tree) to ""))
        while (dirs.isNotEmpty()) {
            val (dir, path) = dirs.removeFirst()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dir)
            val cursor = context.contentResolver.query(children, SCAN_COLUMNS, null, null, null) ?: error("Folder unavailable")
            cursor.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val name = c.getString(1).orEmpty()
                    val mime = c.getString(2)
                    val file = SourceFile(DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(), path + name, c.getLong(3), c.getLong(4))
                    when {
                        mime == Document.MIME_TYPE_DIR && path == "" && name == SIDECAR_DIR -> dirs += id to "$SIDECAR_DIR/"
                        path == "$SIDECAR_DIR/" -> sidecars[name] = file
                        mime == Document.MIME_TYPE_DIR -> if (!name.startsWith('.')) dirs += id to "$path$name/"
                        isEpub(name, mime) -> books += file
                    }
                }
            }
        }
        FolderScan(books, sidecars).also { scan -> scan.books.forEach { paths[it.uri] = it.path } }
    }.getOrNull()

    /** Resumes word counting for any book whose import finished before indexing did. */
    fun resumeIndexing() {
        indexer.launch { dao.unindexedBooks().forEach(::index) }
    }

    private fun index(bookId: Long) {
        indexer.launch {
            val book = dao.book(bookId) ?: return@launch
            val pending = dao.chapters(bookId).first().filter { it.wordCount == null }
            ZipFile(bookFile(book)).use { zip ->
                pending.chunked(32).forEach { batch ->
                    dao.setWordCounts(batch.map { it.copy(wordCount = zip.entryStream(it.href)?.use(::countWords) ?: 0) })
                }
            }
            dao.finishIndexing(bookId)
        }
    }

    private companion object {
        val SCAN_COLUMNS = arrayOf(
            Document.COLUMN_DOCUMENT_ID,
            Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE,
            Document.COLUMN_LAST_MODIFIED,
            Document.COLUMN_SIZE,
        )
        const val READ_WRITE = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
    }
}

fun Context.displayName(uri: Uri): String? =
    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }

/** A document found in a watched folder. [path] is relative to the folder. */
data class SourceFile(val uri: String, val path: String, val modifiedAt: Long, val size: Long)

/** A watched folder's EPUBs and its sidecars by file name. */
class FolderScan(val books: List<SourceFile>, val sidecars: Map<String, SourceFile>)

data class SyncPlan(val added: List<SourceFile>, val updated: List<Pair<Book, SourceFile>>, val removed: List<Book>)

fun isEpub(name: String, mime: String?) = mime == "application/epub+zip" || name.endsWith(".epub", ignoreCase = true)

/** Matches a folder scan against the books imported from that folder. A failed scan ([files] null) changes nothing. */
fun planSync(files: List<SourceFile>?, books: List<Book>): SyncPlan {
    if (files == null) return SyncPlan(emptyList(), emptyList(), emptyList())
    val bySource = books.associateBy { it.sourceUri }
    val found = files.mapTo(HashSet()) { it.uri }
    return SyncPlan(
        added = files.filter { it.uri !in bySource },
        updated = files.mapNotNull { file ->
            bySource[file.uri]?.takeIf { it.sourceModifiedAt != file.modifiedAt || it.sourceSize != file.size }?.let { it to file }
        },
        removed = books.filter { it.sourceUri !in found },
    )
}

/**
 * Carries this book's identity, title and reading state over to a re-imported [fresh] copy. Progress is
 * rescaled by size since updated books usually only gain chapters, and a position past the new last
 * chapter moves to its start. The reader clamps block indices when it opens the chapter.
 */
fun Book.updatedFrom(fresh: Book, oldBytes: Long, newBytes: Long): Book {
    val last = fresh.chapterCount - 1
    val clamped = chapterIndex > last
    return fresh.copy(
        id = id,
        title = title,
        chapterIndex = chapterIndex.coerceAtMost(last),
        blockIndex = if (clamped) 0 else blockIndex,
        scrollOffset = if (clamped) 0 else scrollOffset,
        progress = if (newBytes > 0) (progress * oldBytes / newBytes).coerceIn(0f, 1f) else 0f,
        addedAt = addedAt,
        lastReadAt = lastReadAt,
    )
}
