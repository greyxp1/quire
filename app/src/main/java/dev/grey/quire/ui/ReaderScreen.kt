package dev.grey.quire.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.res.Configuration
import android.icu.text.BreakIterator
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.systemBarsIgnoringVisibility
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.font.createFontFamilyResolver
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import coil3.compose.AsyncImage
import dev.grey.quire.EpubImage
import dev.grey.quire.QuireApp
import dev.grey.quire.data.ReaderSettings
import dev.grey.quire.data.StatusItem
import dev.grey.quire.data.TocEntry
import dev.grey.quire.epub.LINK_TAG
import dev.grey.quire.epub.ReaderBlock
import dev.grey.quire.stats.formatMinutes
import dev.grey.quire.stats.minutesLeft
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext
import java.util.zip.ZipFile

private const val SAVE_DELAY_MS = 600L

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
fun ReaderScreen(bookId: Long, app: QuireApp, settings: ReaderSettings, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    val controller = remember(bookId) { ReaderController(bookId, app.books, scope, app.scope) }
    DisposableEffect(controller) {
        controller.open()
        onDispose { controller.close() }
    }

    var overlay by remember { mutableStateOf(false) }
    var showToc by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showStats by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf<WordSelection?>(null) }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { runCatching { app.dictionary } } }

    val view = LocalView.current
    DisposableEffect(overlay) {
        val window = (view.context as? Activity)?.window
        val insets = window?.let { WindowCompat.getInsetsController(it, view) }
        insets?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (overlay) insets?.show(WindowInsetsCompat.Type.systemBars()) else insets?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { if (!overlay) insets?.show(WindowInsetsCompat.Type.systemBars()) }
    }

    val book = controller.book
    val zip = controller.zip
    if (book == null || zip == null) {
        Box(Modifier.fillMaxSize().background(settings.background))
        return
    }

    val listState = rememberLazyListState(controller.initial.block, controller.initial.offset)
    // Keys come from the same layout as the indices, so positions stay right while the window changes.
    val position by remember {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.firstOrNull()?.let { Position(it.chapter, it.block, -it.offset) } }
    }
    val current = position ?: controller.initial
    val percent = (controller.progress(current) * 100).toInt()
    val wpm = controller.wpm
    val chapterLeft = controller.chapterWordsLeft(current)?.let { formatMinutes(minutesLeft(it, wpm)) }
    val bookLeft = controller.bookWordsLeft(current)?.let { formatMinutes(minutesLeft(it, wpm)) }

    LaunchedEffect(listState) {
        // Reading the pending change emits again once it finishes.
        snapshotFlow {
            val info = listState.layoutInfo
            val first = info.visibleItemsInfo.firstOrNull()
            val last = info.visibleItemsInfo.lastOrNull()
            if (first == null || last == null || controller.resizing != null) null
            else listOf(first.chapter, last.chapter, first.index, info.totalItemsCount - 1 - last.index)
        }.collect { it?.let { (firstChapter, lastChapter, before, after) -> controller.onVisibleRange(firstChapter, lastChapter, before, after) } }
    }
    LaunchedEffect(listState) {
        snapshotFlow { position }.collectLatest {
            delay(SAVE_DELAY_MS)
            it?.let(controller::save)
        }
    }
    LaunchedEffect(listState) { snapshotFlow { position }.collect { it?.let(controller::onPosition) } }
    fun leave() {
        position?.let(controller::save)
        controller.pauseReading(position ?: controller.initial)
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { controller.resumeReading(position ?: controller.initial) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { leave() }
    DisposableEffect(controller) { onDispose { leave() } }
    LaunchedEffect(controller.scrollRequest) {
        val target = controller.scrollRequest ?: return@LaunchedEffect
        controller.indexOf(target)?.let { listState.scrollToItem(it, target.offset) }
        controller.scrollRequest = null
        controller.onJumped(target)
    }

    val context = LocalContext.current
    val onLink: (String) -> Unit = { target ->
        if (target.contains("://") || target.startsWith("mailto:")) {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(target)))
            } catch (_: ActivityNotFoundException) {
            }
        } else {
            controller.followLink(target, current)
        }
    }

    val fg = settings.text
    val fontFamily = rememberFontFamily(app.settings, settings.font)
    val style = remember(settings, fontFamily) {
        TextStyle(
            color = fg,
            fontFamily = fontFamily,
            fontSize = settings.fontSize.sp,
            lineHeight = (settings.fontSize * settings.lineHeight).sp,
            textAlign = if (settings.justify) TextAlign.Justify else TextAlign.Start,
            // Untrimmed leading keeps paragraph gaps at line spacing plus paragraph spacing, as in Moon+.
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
        )
    }
    // Page text keeps the chosen font's weights like other readers do, even with the system Bold text setting on.
    val pageFonts = remember(context) {
        val config = Configuration(context.resources.configuration)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) config.fontWeightAdjustment = 0
        createFontFamilyResolver(context.createConfigurationContext(config))
    }
    val bars = WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout).asPaddingValues()
    val statusHeight = if (settings.statusBar) 28.dp else 0.dp

    Box(
        Modifier.fillMaxSize().background(settings.background).pointerInput(controller) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                controller.onActivity()
            }
        },
    ) {
        CompositionLocalProvider(LocalFontFamilyResolver provides pageFonts) {
            LazyColumn(
                state = listState,
                // Padding outside the list clips scrolling text to a band clear of the hidden bars and camera cutout.
                modifier = Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { overlay = !overlay } }.padding(
                    top = bars.calculateTopPadding() + 32.dp,
                    bottom = bars.calculateBottomPadding() + statusHeight + 45.dp,
                ),
                contentPadding = PaddingValues(horizontal = settings.margin.dp),
            ) {
                controller.window.forEachIndexed { n, chapter ->
                    val skip = if (n == 0) controller.skip else 0
                    items(
                        count = chapter.blocks.size - skip,
                        key = { (chapter.index.toLong() shl 32) or (skip + it).toLong() },
                        contentType = { chapter.blocks[skip + it]::class },
                    ) { j ->
                        val i = skip + j
                        Block(
                            block = chapter.blocks[i],
                            style = style,
                            settings = settings,
                            zip = zip,
                            highlight = selection?.takeIf { it.chapter == chapter.index && it.block == i }?.range,
                            onTap = { overlay = !overlay },
                            onLink = onLink,
                            onLongPress = { text, offset -> wordAt(text, offset, chapter.index, i)?.let { selection = it } },
                        )
                    }
                }
            }
        }

        if (settings.statusBar && !overlay) {
            Row(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(settings.background)
                    .padding(bottom = bars.calculateBottomPadding())
                    .padding(horizontal = settings.margin.dp).height(statusHeight),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val small = MaterialTheme.typography.labelSmall.copy(color = fg.faded)
                Text(controller.chapterTitle(current.chapter), Modifier.weight(1f), style = small, maxLines = 1, overflow = TextOverflow.Ellipsis)
                for (item in StatusItem.entries) {
                    if (item !in settings.statusItems) continue
                    val text = when (item) {
                        StatusItem.Progress -> "$percent%"
                        StatusItem.ChapterTime -> chapterLeft?.let { "$it left in chapter" }
                        StatusItem.BookTime -> bookLeft?.let { "$it left in book" }
                    } ?: continue
                    Text(text, Modifier.padding(start = 16.dp), style = small, maxLines = 1)
                }
            }
        }

        if (overlay) {
            Surface(Modifier.align(Alignment.TopCenter).fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(
                    Modifier.windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                        .height(56.dp).padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Library") }
                    Column(Modifier.weight(1f)) {
                        Text(book.title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            controller.chapterTitle(current.chapter),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (controller.history.isNotEmpty()) TextButton(controller::goBack) { Text("Go back") }
                    IconButton({ showToc = true }) { Icon(Icons.AutoMirrored.Filled.List, "Contents") }
                    IconButton({
                        controller.flush(current)
                        showStats = true
                    }) { Icon(Icons.Default.Info, "Reading stats") }
                    IconButton({ showSettings = true }) { Icon(Icons.Default.Settings, "Reading settings") }
                }
            }
            Surface(Modifier.align(Alignment.BottomCenter).fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceContainer) {
                Row(
                    Modifier.windowInsetsPadding(WindowInsets.systemBars.union(WindowInsets.displayCutout).only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                        .padding(horizontal = 4.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton({ controller.jumpTo(Position(current.chapter - 1, 0), current) }, enabled = current.chapter > 0) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous chapter")
                    }
                    Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("%.1f%%".format(controller.progress(current) * 100), style = MaterialTheme.typography.titleSmall)
                        bookLeft?.let {
                            Text("$it left", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    IconButton(
                        { controller.jumpTo(Position(current.chapter + 1, 0), current) },
                        enabled = current.chapter < controller.chapterCount - 1,
                    ) {
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next chapter")
                    }
                }
            }
        }
    }

    if (showToc) TocSheet(bookId, controller, current) { showToc = false }

    if (showSettings) SettingsSheet(app.settings, settings, onDismiss = { showSettings = false })

    if (showStats) {
        StatsSheet(bookId, app.books.dao, BookOutlook(bookLeft, chapterLeft, wpm, controller.totalWords)) {
            showStats = false
        }
    }

    selection?.let { DefinitionSheet(it.word, app) { selection = null } }
}

// Kept out of ReaderScreen so reader updates, such as word counts arriving, skip it. Recomposing the
// sheet cancels drags and flings in its list.
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TocSheet(bookId: Long, controller: ReaderController, current: Position, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        val entries by produceState<List<TocEntry>?>(null) {
            value = controller.toc().ifEmpty {
                List(controller.chapterCount) { TocEntry(bookId, it, controller.chapterTitle(it), 0, it, null) }
            }
        }
        entries?.let { list ->
            val active = list.indexOfLast { it.chapterIndex <= current.chapter }.coerceAtLeast(0)
            LazyColumn(state = rememberLazyListState((active - 3).coerceAtLeast(0))) {
                itemsIndexed(list, key = { _, e -> e.position }) { i, entry ->
                    Text(
                        entry.title,
                        Modifier.fillMaxWidth()
                            .clickable {
                                controller.jumpToEntry(entry, current)
                                onDismiss()
                            }
                            .padding(start = 24.dp + 16.dp * entry.depth, end = 24.dp, top = 12.dp, bottom = 12.dp),
                        fontWeight = if (i == active) FontWeight.Bold else null,
                        color = if (i == active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun Block(
    block: ReaderBlock,
    style: TextStyle,
    settings: ReaderSettings,
    zip: ZipFile,
    highlight: TextRange?,
    onTap: () -> Unit,
    onLink: (String) -> Unit,
    onLongPress: (String, Int) -> Unit,
) {
    val spacing = settings.paragraphSpacing.dp
    when (block) {
        is ReaderBlock.ChapterHeader -> Column(Modifier.fillMaxWidth().padding(top = if (block.chapterIndex > 0) 72.dp else 16.dp, bottom = 40.dp)) {
            if (block.chapterIndex > 0) HorizontalDivider(Modifier.width(48.dp), color = style.color.faded)
            block.title?.let {
                Spacer(Modifier.height(40.dp))
                val size = style.fontSize * 1.45f
                Text(it, style = style.copy(fontSize = size, lineHeight = size * 1.25f, textAlign = TextAlign.Start))
            }
        }
        is ReaderBlock.Heading -> {
            val scale = when (block.level) {
                1 -> 1.5f
                2 -> 1.3f
                3 -> 1.15f
                else -> 1f
            }
            ReaderText(
                block.text,
                style.copy(fontSize = style.fontSize * scale, lineHeight = style.lineHeight * scale, fontWeight = FontWeight.Bold, textAlign = TextAlign.Start),
                Modifier.padding(top = spacing * 2, bottom = spacing),
                highlight, onTap, onLink, onLongPress,
            )
        }
        is ReaderBlock.Paragraph -> ReaderText(block.text, style, Modifier.padding(bottom = spacing), highlight, onTap, onLink, onLongPress)
        is ReaderBlock.BlockQuote -> {
            val bar = style.color.copy(alpha = 0.3f)
            ReaderText(
                block.text,
                style,
                Modifier.padding(bottom = spacing)
                    .drawBehind { drawRect(bar, size = Size(3.dp.toPx(), size.height)) }
                    .padding(start = 16.dp),
                highlight, onTap, onLink, onLongPress,
            )
        }
        ReaderBlock.Divider -> Box(Modifier.fillMaxWidth().padding(vertical = spacing * 2), contentAlignment = Alignment.Center) {
            HorizontalDivider(Modifier.width(96.dp), color = style.color.faded)
        }
        is ReaderBlock.Image -> AsyncImage(
            model = EpubImage(zip, block.path),
            contentDescription = block.alt,
            modifier = Modifier.fillMaxWidth().padding(vertical = spacing).heightIn(max = LocalConfiguration.current.screenHeightDp.dp * 0.9f),
            contentScale = ContentScale.Fit,
        )
    }
}

@Composable
private fun ReaderText(
    text: AnnotatedString,
    style: TextStyle,
    modifier: Modifier,
    highlight: TextRange?,
    onTap: () -> Unit,
    onLink: (String) -> Unit,
    onLongPress: (String, Int) -> Unit,
) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val tap by rememberUpdatedState(onTap)
    val link by rememberUpdatedState(onLink)
    val longPress by rememberUpdatedState(onLongPress)
    val shown = if (highlight == null) text else remember(text, highlight, style.color) {
        AnnotatedString.Builder(text).apply {
            addStyle(SpanStyle(background = style.color.copy(alpha = 0.2f)), highlight.start, highlight.end)
        }.toAnnotatedString()
    }
    Text(
        shown,
        modifier.fillMaxWidth().pointerInput(text) {
            // Returns the character under the finger, ignoring blank space past a line's end.
            fun offsetAt(x: Float, y: Float): Int? {
                val l = layout ?: return null
                val line = l.getLineForVerticalPosition(y)
                if (x < l.getLineLeft(line) || x > l.getLineRight(line)) return null
                return l.getOffsetForPosition(androidx.compose.ui.geometry.Offset(x, y))
            }
            detectTapGestures(
                onTap = { p ->
                    val target = offsetAt(p.x, p.y)?.let { text.getStringAnnotations(LINK_TAG, it, it).firstOrNull() }
                    if (target != null) link(target.item) else tap()
                },
                onLongPress = { p -> offsetAt(p.x, p.y)?.let { longPress(text.text, it) } },
            )
        },
        style = style,
        onTextLayout = { layout = it },
    )
}

/** A word picked from reader text. */
data class WordSelection(val word: String, val chapter: Int, val block: Int, val range: TextRange)

fun wordAt(text: String, offset: Int, chapter: Int, block: Int): WordSelection? {
    if (text.isEmpty()) return null
    val at = offset.coerceIn(0, text.length - 1)
    val words = BreakIterator.getWordInstance().apply { setText(text) }
    val end = words.following(at).takeIf { it != BreakIterator.DONE } ?: text.length
    val start = words.previous().takeIf { it != BreakIterator.DONE } ?: 0
    val word = text.substring(start, end)
    if (word.none { it.isLetterOrDigit() }) return null
    return WordSelection(word, chapter, block, TextRange(start, end))
}

// List keys pack the chapter index above the block index.
private val LazyListItemInfo.chapter get() = ((key as Long) ushr 32).toInt()
private val LazyListItemInfo.block get() = (key as Long).toInt()
