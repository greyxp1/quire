package dev.grey.quire.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import dev.grey.quire.data.Book
import dev.grey.quire.data.BookRepository
import dev.grey.quire.data.Chapter
import dev.grey.quire.data.ReadingSession
import dev.grey.quire.data.SpeedSample
import dev.grey.quire.data.TocEntry
import dev.grey.quire.epub.ParsedChapter
import dev.grey.quire.epub.ReaderBlock
import dev.grey.quire.epub.entryStream
import dev.grey.quire.epub.parseChapter
import dev.grey.quire.stats.ReadingTracker
import dev.grey.quire.stats.readingDay
import dev.grey.quire.stats.readingSpeed
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.zip.ZipFile

data class Position(val chapter: Int, val block: Int, val offset: Int = 0)

data class SearchHit(
    val chapter: Int,
    val chapterTitle: String,
    val block: Int,
    val text: String,
    val matchStart: Int,
    val matchEnd: Int,
)

private const val CACHE_CHAPTERS = 7
private const val WINDOW_CHAPTERS = 4
private const val EDGE_ITEMS = 8

// Lazy lists find their first visible item's key only within about 100 items of its last index,
// so blocks above the viewport are added or removed in smaller steps, one per frame.
private const val SHIFT_STEP = 64

private const val SPEED_SAMPLES = 20
private const val MIN_SESSION_MS = 5_000L

// Without exact counts, XHTML averages roughly one word per six bytes.
private const val WORDS_PER_BYTE = 1.0 / 6

/**
 * Keeps a small contiguous window of parsed chapters for the reader list. Only visible
 * chapters and their neighbors are ever parsed, so opening cost does not grow with book size.
 * All state is touched on the main thread and parsing runs on [Dispatchers.IO].
 */
class ReaderController(
    private val bookId: Long,
    private val repo: BookRepository,
    private val scope: CoroutineScope,
    private val saveScope: CoroutineScope,
) {
    var book by mutableStateOf<Book?>(null)
        private set

    /** True when the book is gone or its EPUB cannot be read. */
    var failed by mutableStateOf(false)
        private set
    var zip: ZipFile? = null
        private set
    var window by mutableStateOf<List<ParsedChapter>>(emptyList())
        private set

    /** Leading blocks of the first window chapter kept out of the list while it is revealed or trimmed. */
    var skip by mutableIntStateOf(0)
        private set

    /** The window change in progress, which holds off further changes until it finishes. */
    var resizing by mutableStateOf<Job?>(null)
        private set
    var scrollRequest by mutableStateOf<Position?>(null)
    var initial = Position(0, 0)
        private set
    private val undoStack = mutableStateListOf<Position>()
    private val redoStack = mutableStateListOf<Position>()
    val canUndo get() = undoStack.isNotEmpty()
    val canRedo get() = redoStack.isNotEmpty()

    // Hrefs and titles stay as opened while [stats] follows word counting.
    private var chapters: List<Chapter> = emptyList()
    private var stats by mutableStateOf<List<Chapter>>(emptyList())
    private val cache = LruCache<Int, ParsedChapter>(CACHE_CHAPTERS)
    private val loading = HashMap<Int, Deferred<ParsedChapter>>()
    private var toc: List<TocEntry>? = null

    val chapterCount get() = chapters.size

    private val prefix by derivedStateOf {
        val s = stats
        val indexedWords = s.sumOf { (it.wordCount ?: 0).toLong() }
        val indexedBytes = s.sumOf { if (it.wordCount != null) it.byteSize else 0L }
        val ratio = if (indexedBytes > 0) indexedWords.toDouble() / indexedBytes else WORDS_PER_BYTE
        DoubleArray(s.size + 1).also { sums ->
            s.forEachIndexed { i, c -> sums[i + 1] = sums[i] + (c.wordCount?.toDouble() ?: (c.byteSize * ratio)) }
        }
    }

    fun open() = scope.launch {
        repo.openBook = bookId
        val b = repo.dao.book(bookId)
        val chapterFlow = repo.dao.chapters(bookId)
        chapters = chapterFlow.first()
        zip = b?.takeIf { chapters.isNotEmpty() }?.let { withContext(Dispatchers.IO) { runCatching { ZipFile(repo.bookFile(it)) }.getOrNull() } }
        if (b == null || zip == null) {
            failed = true
            return@launch
        }
        session = repo.sessionWrites.withLock { repo.dao.sessions(bookId, 1).first().firstOrNull() }
            ?.takeIf { readingDay(it.startedAt) == readingDay(now()) }
        // Stats load before the book shows so reading positions map to words from the start.
        stats = chapters
        launch { chapterFlow.collect { stats = it } }
        val chapter = chapter(b.chapterIndex.coerceIn(chapters.indices))
        initial = Position(chapter.index, b.blockIndex.coerceIn(0, chapter.blocks.lastIndex), b.scrollOffset)
        window = listOf(chapter)
        book = b
        prefetch(chapter.index)
    }

    fun close() {
        if (repo.openBook == bookId) repo.openBook = null
        zip?.close()
    }

    private suspend fun chapter(index: Int): ParsedChapter {
        cache[index]?.let { return it }
        val parsed = loading.getOrPut(index) { scope.async(Dispatchers.IO) { parse(index) } }.await()
        loading.remove(index)
        cache.put(index, parsed)
        return parsed
    }

    private fun parse(index: Int): ParsedChapter {
        val ref = chapters[index]
        val parsed = runCatching { zip?.entryStream(ref.href)?.use { parseChapter(it, index, ref.href, ref.title) } }.getOrNull()
            ?: return ParsedChapter(index, listOf(ReaderBlock.ChapterHeader(index, ref.title)), emptyMap())
        if (parsed.blocks.none { it is ReaderBlock.Image }) return parsed
        val sized = parsed.blocks.map { block ->
            if (block is ReaderBlock.Image) block.copy(aspectRatio = imageAspectRatio(block.path)) else block
        }
        return ParsedChapter(parsed.index, sized, parsed.anchors)
    }

    /** Reads only image header dimensions so LazyColumn reserves exact height before Coil decodes pixels. */
    private fun imageAspectRatio(path: String): Float? = runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        zip?.entryStream(path)?.use { BitmapFactory.decodeStream(it, null, opts) }
        if (opts.outWidth > 0 && opts.outHeight > 0) opts.outWidth.toFloat() / opts.outHeight.toFloat() else null
    }.getOrNull()

    private fun prefetch(index: Int) {
        for (i in intArrayOf(index - 1, index + 1)) if (i in chapters.indices && cache[i] == null) scope.launch { chapter(i) }
    }

    fun indexOf(position: Position): Int? {
        var start = -skip
        for (chapter in window) {
            if (chapter.index == position.chapter) return (start + position.block.coerceIn(0, chapter.blocks.lastIndex)).coerceAtLeast(0)
            start += chapter.blocks.size
        }
        return null
    }

    /**
     * Grows the window when the list nears either end and trims chapters more than a chapter away
     * from view, one change at a time. [before] and [after] count list items outside the visible range.
     */
    fun onVisibleRange(firstChapter: Int, lastChapter: Int, before: Int, after: Int) {
        if (resizing != null || window.isEmpty()) return
        val head = window.first()
        val tail = window.last()
        when {
            after < EDGE_ITEMS && tail.index + 1 < chapters.size -> resize {
                window = window + chapter(tail.index + 1)
                prefetch(tail.index + 1)
            }
            before < EDGE_ITEMS && head.index > 0 -> resize {
                val chapter = chapter(head.index - 1)
                // Added hidden so the list is unchanged, then revealed in steps the list can follow.
                window = listOf(chapter) + window
                skip = chapter.blocks.size
                while (skip > 0) {
                    withFrameNanos {}
                    skip = (skip - SHIFT_STEP).coerceAtLeast(0)
                }
                // Lets the last step lay out before the next change reads the visible range.
                withFrameNanos {}
                prefetch(chapter.index)
            }
            window.size > WINDOW_CHAPTERS && head.index < firstChapter - 1 -> resize {
                while (skip < head.blocks.size) {
                    withFrameNanos {}
                    skip = (skip + SHIFT_STEP).coerceAtMost(head.blocks.size)
                }
                window = window.drop(1)
                skip = 0
            }
            window.size > WINDOW_CHAPTERS && tail.index > lastChapter + 1 -> window = window.dropLast(1)
        }
    }

    fun jumpTo(target: Position, from: Position) {
        if (target.chapter !in chapters.indices) return
        // Repeated jumps before the list moves all start from the same place.
        if (undoStack.lastOrNull()?.let { it.chapter == from.chapter && it.block == from.block } != true) undoStack.add(from)
        redoStack.clear()
        move(target)
    }

    fun undo(current: Position) = step(undoStack, redoStack, current)

    fun redo(current: Position) = step(redoStack, undoStack, current)

    private fun step(source: MutableList<Position>, target: MutableList<Position>, current: Position) {
        source.removeLastOrNull()?.let {
            target.add(current)
            move(it)
        }
    }

    /**
     * Holds the window as the jump's change in progress until the list has scrolled to [target]. Otherwise the
     * range still visible before the scroll starts a resize that shifts the list under the requested index.
     */
    private fun move(target: Position) {
        jumping = true
        resizing?.cancel()
        scrollRequest = null
        resize {
            val chapter = chapter(target.chapter)
            if (window.none { it.index == chapter.index }) window = listOf(chapter)
            skip = 0
            scrollRequest = target.copy(block = target.block.coerceIn(0, chapter.blocks.lastIndex))
            prefetch(chapter.index)
            snapshotFlow { scrollRequest }.first { it == null }
        }
    }

    private fun resize(change: suspend CoroutineScope.() -> Unit) {
        val job = scope.launch(block = change)
        resizing = job
        job.invokeOnCompletion { if (resizing === job) resizing = null }
    }

    /** Follows an internal "path#fragment" link. */
    fun followLink(target: String, from: Position) = scope.launch {
        val index = chapters.indexOfFirst { it.href == target.substringBefore('#') }
        if (index < 0) return@launch
        val anchor = target.substringAfter('#', "")
        jumpTo(Position(index, if (anchor.isEmpty()) 0 else chapter(index).anchors[anchor] ?: 0), from)
    }

    suspend fun toc(): List<TocEntry> = toc ?: repo.dao.toc(bookId).also { toc = it }

    fun jumpToEntry(entry: TocEntry, from: Position) = scope.launch {
        val block = entry.fragment?.let { chapter(entry.chapterIndex).anchors[it] } ?: 0
        jumpTo(Position(entry.chapterIndex, block), from)
    }

    fun chapterTitle(index: Int) = chapters.getOrNull(index)?.title ?: "Chapter ${index + 1}"

    /** Exact or estimated words in the book, or null before chapter stats load. */
    val totalWords get() = prefix.takeIf { it.size == chapters.size + 1 && it.last() > 0 }?.last()

    /** Words up to and including the block at [position]. */
    fun wordsAt(position: Position): Double? {
        val sums = prefix
        if (sums.size != chapters.size + 1 || sums.last() <= 0) return null
        val c = position.chapter.coerceIn(chapters.indices)
        val blocks = window.firstOrNull { it.index == c }?.blocks?.size ?: return sums[c]
        return sums[c] + (sums[c + 1] - sums[c]) * (position.block + 1).coerceAtMost(blocks) / blocks
    }

    fun chapterWordsLeft(position: Position) = wordsAt(position)?.let { prefix[position.chapter + 1] - it }

    fun bookWordsLeft(position: Position) = wordsAt(position)?.let { prefix.last() - it }

    fun progress(position: Position): Float {
        val words = wordsAt(position) ?: return 0f
        return (words / prefix.last()).toFloat().coerceIn(0f, 1f)
    }

    /** Saves on [saveScope] so leaving the reader cannot cancel the write. */
    fun save(position: Position): Job {
        val progress = progress(position)
        val now = System.currentTimeMillis()
        return saveScope.launch { repo.dao.savePosition(bookId, position.chapter, position.block, position.offset, progress, now) }
    }

    private val tracker = ReadingTracker()
    // Totals of the reading day this reader continues, to which the tracker's counts are added.
    private var session: ReadingSession? = null
    private val sessionIds = HashMap<Long, Long>()
    private var jumping = false
    private var bookSpeed by mutableStateOf(emptyList<SpeedSample>())
    private var allSpeed by mutableStateOf(emptyList<SpeedSample>())
    private var live by mutableStateOf(SpeedSample(0, 0))

    /** Rolling words per minute including the reading day in progress. */
    val wpm by derivedStateOf { readingSpeed(listOf(live) + bookSpeed, listOf(live) + allSpeed) }

    private fun now() = System.currentTimeMillis()

    private fun updateLive() {
        val base = session
        live = SpeedSample((base?.wordsRead ?: 0) + tracker.wordsRead, (base?.readingMs ?: 0) + tracker.readingMs)
    }

    fun resumeReading(position: Position) {
        val words = wordsAt(position) ?: return
        val now = now()
        val last = session
        if (last == null || readingDay(last.startedAt) != readingDay(now)) {
            tracker.reset()
            session = ReadingSession(
                bookId = bookId, startedAt = now, endedAt = now, activeMs = 0, readingMs = 0, wordsRead = 0,
                startChapter = position.chapter, endChapter = position.chapter,
            )
        }
        updateLive()
        loadSpeed()
        tracker.resume(now, words)
    }

    /** Saves [position] and the reading day, then mirrors both to the book's sidecar or server. */
    fun pauseReading(position: Position?) {
        val saved = position?.let(::save)
        tracker.pause(now())
        updateLive()
        val flushed = flush(position ?: initial)
        saveScope.launch {
            listOfNotNull(saved, flushed).joinAll()
            repo.writeSidecar(bookId)
            repo.pushState(bookId)
        }
    }

    fun onActivity() = tracker.touch(now())

    fun onPosition(position: Position) {
        if (jumping) return onActivity()
        tracker.move(now(), wordsAt(position) ?: return)
        updateLive()
    }

    /** Called once a jump has scrolled to [target], so the jump never counts as reading. */
    fun onJumped(target: Position) {
        jumping = false
        wordsAt(target)?.let { tracker.jump(now(), it) }
        updateLive()
    }

    /** Writes the reading day's totals once this reader has been active long enough to matter. */
    fun flush(position: Position): Job? {
        val base = session ?: return null
        if (tracker.activeMs < MIN_SESSION_MS) return null
        val updated = base.copy(
            endedAt = now(),
            activeMs = base.activeMs + tracker.activeMs,
            readingMs = base.readingMs + tracker.readingMs,
            wordsRead = base.wordsRead + tracker.wordsRead,
            endChapter = position.chapter,
        )
        return saveScope.launch {
            repo.sessionWrites.withLock {
                // Rows are keyed by start time here so their id never crosses threads.
                val id = sessionIds[updated.startedAt] ?: updated.id
                val inserted = repo.dao.saveDay(updated.copy(id = id))
                if (id == 0L) sessionIds[updated.startedAt] = inserted
            }
        }
    }

    /**
     * Streams case-insensitive matches across chapters (up to [upToChapter] when spoiler-free mode is on).
     * Skips chapters whose raw XHTML does not contain [query] before parsing blocks, so searching multi-million-word
     * books stays fast.
     */
    fun search(query: String, upToChapter: Int?, limit: Int = 200): Flow<SearchHit> = flow {
        val needle = query.trim()
        if (needle.length < 2) return@flow
        val archive = zip ?: return@flow
        val last = (upToChapter ?: chapters.lastIndex).coerceIn(0, chapters.lastIndex)
        var count = 0
        for (idx in 0..last) {
            currentCoroutineContext().ensureActive()
            val ref = chapters[idx]
            val parsed = cache[idx] ?: run {
                val raw = runCatching { archive.entryStream(ref.href)?.bufferedReader()?.use { it.readText() } }.getOrNull()
                    ?: continue
                if (!raw.contains(needle, ignoreCase = true)) continue
                runCatching { parseChapter(raw.byteInputStream(), idx, ref.href, ref.title) }.getOrNull() ?: continue
            }
            val title = ref.title ?: "Chapter ${idx + 1}"
            for ((blockIdx, block) in parsed.blocks.withIndex()) {
                val text = when (block) {
                    is ReaderBlock.Paragraph -> block.text.text
                    is ReaderBlock.BlockQuote -> block.text.text
                    is ReaderBlock.Heading -> block.text.text
                    else -> continue
                }
                val start = text.indexOf(needle, ignoreCase = true)
                if (start >= 0) {
                    emit(SearchHit(idx, title, blockIdx, text, start, start + needle.length))
                    if (++count >= limit) return@flow
                }
            }
        }
    }.flowOn(Dispatchers.IO)

    /** Loads past reading days after pending writes, leaving out the one that [live] covers. */
    private fun loadSpeed() = scope.launch {
        repo.sessionWrites.withLock {
            val exclude = session?.let { sessionIds[it.startedAt] ?: it.id } ?: 0L
            bookSpeed = repo.dao.speed(bookId, exclude, SPEED_SAMPLES)
            allSpeed = repo.dao.speed(null, exclude, SPEED_SAMPLES)
        }
    }
}
