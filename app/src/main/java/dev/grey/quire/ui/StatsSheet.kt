package dev.grey.quire.ui

import android.text.format.DateUtils
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.grey.quire.data.BookRepository
import dev.grey.quire.data.ReadingTotals
import dev.grey.quire.data.ServerReader
import dev.grey.quire.stats.formatMinutes
import dev.grey.quire.stats.readingDay
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import java.text.NumberFormat
import java.time.ZoneId
import kotlin.math.roundToInt

private const val PAGE = 30

/** What the reader knows about the open book at the moment the sheet opens. */
data class BookOutlook(val bookLeft: String?, val chapterLeft: String?, val wpm: Double, val totalWords: Double?)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalCoroutinesApi::class)
@Composable
fun StatsSheet(bookId: Long, repo: BookRepository, outlook: BookOutlook, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val dao = repo.dao
    // Comparing needs someone else, so a lone reader adds nothing to the sections above.
    val readers by produceState<List<ServerReader>?>(null, bookId) { value = repo.readers(bookId)?.takeIf { it.size > 1 } }
    val numbers = remember { NumberFormat.getIntegerInstance() }
    val empty = ReadingTotals(0, 0, 0, 0)
    val book by remember(bookId) { dao.totals(bookId) }.collectAsStateWithLifecycle(empty)
    val all by remember { dao.totals(null) }.collectAsStateWithLifecycle(empty)
    val limit = remember { MutableStateFlow(PAGE) }
    val recent by remember(bookId) { limit.flatMapLatest { dao.sessions(bookId, it) } }.collectAsStateWithLifecycle(emptyList())
    val listState = rememberLazyListState()
    LaunchedEffect(listState) {
        snapshotFlow { listState.layoutInfo.run { (visibleItemsInfo.lastOrNull()?.index ?: 0) >= totalItemsCount - 5 } && recent.size >= limit.value }
            .collect { more -> if (more) limit.value += PAGE }
    }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    ModalBottomSheet(onDismiss, Modifier.belowStatusBar()) {
        LazyColumn(state = listState, contentPadding = PaddingValues(start = 24.dp, end = 24.dp, bottom = 32.dp)) {
            item { Heading("This book") }
            outlook.bookLeft?.let { item { Stat("Time left", it) } }
            outlook.chapterLeft?.let { item { Stat("Time left in chapter", it) } }
            item { Stat("Speed", "${outlook.wpm.roundToInt()} wpm") }
            item { Stat("Time read", formatMinutes(book.activeMs / 60_000.0)) }
            item {
                val total = outlook.totalWords?.let { " of ${numbers.format(it.roundToInt())}" }.orEmpty()
                Stat("Words read", numbers.format(book.wordsRead) + total)
            }

            readers?.let { list ->
                item { Heading("Readers") }
                items(list) { r ->
                    val small = MaterialTheme.typography.bodyMedium
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Text(r.name, Modifier.weight(1f), style = small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(r.progress?.let { "${(it * 100).roundToInt()}%" }.orEmpty(), Modifier.width(48.dp), style = small, color = muted, textAlign = TextAlign.End)
                        Text(r.chapterIndex?.let { "Ch. ${it + 1}" }.orEmpty(), Modifier.width(64.dp), style = small, color = muted, textAlign = TextAlign.End)
                        Text(r.wpm?.let { "${it.roundToInt()} wpm" }.orEmpty(), Modifier.width(72.dp), style = small, color = muted, textAlign = TextAlign.End)
                        Text(formatMinutes(r.activeMs / 60_000.0), Modifier.width(80.dp), style = small, color = muted, textAlign = TextAlign.End)
                    }
                }
            }

            item { Heading("All books") }
            item { Stat("Time read", formatMinutes(all.activeMs / 60_000.0)) }
            item { Stat("Words read", numbers.format(all.wordsRead)) }
            if (all.readingMs > 0) item { Stat("Average speed", "${(all.wordsRead * 60_000.0 / all.readingMs).roundToInt()} wpm") }
            item { Stat("Books", numbers.format(all.books)) }

            if (recent.isNotEmpty()) item { Heading("Days") }
            items(recent, key = { it.id }) { s ->
                val small = MaterialTheme.typography.bodyMedium
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                    Text(
                        DateUtils.formatDateTime(
                            context,
                            readingDay(s.startedAt).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli(),
                            DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH,
                        ),
                        Modifier.weight(1f),
                        style = small,
                    )
                    Text(formatMinutes(s.activeMs / 60_000.0), Modifier.width(64.dp), style = small, color = muted, textAlign = TextAlign.End)
                    Text("${numbers.format(s.wordsRead)} words", Modifier.width(96.dp), style = small, color = muted, textAlign = TextAlign.End)
                    Text(
                        if (s.readingMs > 0) "${(s.wordsRead * 60_000.0 / s.readingMs).roundToInt()} wpm" else "",
                        Modifier.width(72.dp),
                        style = small,
                        color = muted,
                        textAlign = TextAlign.End,
                    )
                }
            }
        }
    }
}

@Composable
private fun Heading(text: String) {
    Text(
        text,
        Modifier.padding(top = 16.dp, bottom = 4.dp),
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun Stat(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(label, Modifier.weight(1f))
        Text(value, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
