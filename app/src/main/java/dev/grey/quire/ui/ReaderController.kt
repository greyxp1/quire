package dev.grey.quire.ui

import android.util.LruCache
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.grey.quire.data.Book
import dev.grey.quire.data.BookRepository
import dev.grey.quire.data.ChapterRef
import dev.grey.quire.data.ChapterStat
import dev.grey.quire.data.TocEntry
import dev.grey.quire.epub.ParsedChapter
import dev.grey.quire.epub.ReaderBlock
import dev.grey.quire.epub.entryStream
import dev.grey.quire.epub.parseChapter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.zip.ZipFile

data class Position(val chapter: Int, val block: Int, val offset: Int = 0)

private const val CACHE_CHAPTERS = 7
private const val WINDOW_CHAPTERS = 4
private const val EDGE_ITEMS = 8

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
    var zip: ZipFile? = null
        private set
    var window by mutableStateOf<List<ParsedChapter>>(emptyList())
        private set
    var scrollRequest by mutableStateOf<Position?>(null)
    var initial = Position(0, 0)
        private set
    val history = mutableStateListOf<Position>()

    private var chapters: List<ChapterRef> = emptyList()
    private var stats by mutableStateOf<List<ChapterStat>>(emptyList())
    private val cache = LruCache<Int, ParsedChapter>(CACHE_CHAPTERS)
    private val loading = HashMap<Int, Deferred<ParsedChapter>>()
    private var extending = false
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
        val b = repo.dao.book(bookId) ?: return@launch
        withContext(Dispatchers.IO) {
            zip = ZipFile(repo.bookFile(b))
            chapters = repo.dao.chapterRefs(bookId)
        }
        if (chapters.isEmpty()) return@launch
        launch { repo.dao.chapterStats(bookId).collect { stats = it } }
        val chapter = chapter(b.chapterIndex.coerceIn(chapters.indices))
        initial = Position(chapter.index, b.blockIndex.coerceIn(0, chapter.blocks.lastIndex), b.scrollOffset)
        window = listOf(chapter)
        book = b
        prefetch(chapter.index)
    }

    fun close() {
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
        return runCatching { zip?.entryStream(ref.href)?.use { parseChapter(it, index, ref.href, ref.title) } }.getOrNull()
            ?: ParsedChapter(index, listOf(ReaderBlock.ChapterHeader(index, ref.title)), emptyMap())
    }

    private fun prefetch(index: Int) {
        for (i in intArrayOf(index - 1, index + 1)) if (i in chapters.indices && cache[i] == null) scope.launch { chapter(i) }
    }

    /** Maps a list index to its position, or null when the window is empty. */
    fun locate(index: Int, offset: Int): Position? {
        var start = 0
        for (chapter in window) {
            if (index < start + chapter.blocks.size) return Position(chapter.index, index - start, offset)
            start += chapter.blocks.size
        }
        return window.lastOrNull()?.let { Position(it.index, it.blocks.lastIndex, 0) }
    }

    fun indexOf(position: Position): Int? {
        var start = 0
        for (chapter in window) {
            if (chapter.index == position.chapter) return start + position.block.coerceIn(0, chapter.blocks.lastIndex)
            start += chapter.blocks.size
        }
        return null
    }

    /** Grows the window when the visible range nears either end and trims chapters far from view. */
    fun onVisibleRange(first: Int, last: Int) {
        if (extending || window.isEmpty()) return
        val total = window.sumOf { it.blocks.size }
        val head = window.first().index
        val tail = window.last().index
        val target = when {
            last >= total - EDGE_ITEMS && tail + 1 < chapters.size -> tail + 1
            first <= EDGE_ITEMS && head > 0 -> head - 1
            else -> return
        }
        val visibleFirst = locate(first, 0)?.chapter ?: return
        val visibleLast = locate(last, 0)?.chapter ?: return
        extending = true
        scope.launch {
            try {
                val chapter = chapter(target)
                var next = if (target > tail) window + chapter else listOf(chapter) + window
                while (next.size > WINDOW_CHAPTERS) {
                    next = when {
                        next.first().index < visibleFirst -> next.drop(1)
                        next.last().index > visibleLast -> next.dropLast(1)
                        else -> break
                    }
                }
                window = next
                prefetch(target)
            } finally {
                extending = false
            }
        }
    }

    fun jumpTo(target: Position, from: Position?) = scope.launch {
        if (target.chapter !in chapters.indices) return@launch
        from?.let(history::add)
        val chapter = chapter(target.chapter)
        if (window.none { it.index == chapter.index }) window = listOf(chapter)
        scrollRequest = target.copy(block = target.block.coerceIn(0, chapter.blocks.lastIndex))
        prefetch(chapter.index)
    }

    fun goBack() {
        history.removeLastOrNull()?.let { jumpTo(it, null) }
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

    fun progress(position: Position): Float {
        val sums = prefix
        if (sums.size != chapters.size + 1 || sums.last() <= 0) return 0f
        val blocks = window.firstOrNull { it.index == position.chapter }?.blocks?.size ?: return (sums[position.chapter] / sums.last()).toFloat()
        val within = (position.block + 1).toDouble() / blocks
        return ((sums[position.chapter] + (sums[position.chapter + 1] - sums[position.chapter]) * within) / sums.last())
            .toFloat().coerceIn(0f, 1f)
    }

    /** Saves on [saveScope] so leaving the reader cannot cancel the write. */
    fun save(position: Position) {
        val progress = progress(position)
        val now = System.currentTimeMillis()
        saveScope.launch { repo.dao.savePosition(bookId, position.chapter, position.block, position.offset, progress, now) }
    }
}
