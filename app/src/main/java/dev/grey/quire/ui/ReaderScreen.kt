package dev.grey.quire.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.icu.text.BreakIterator
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.materialIcon
import androidx.compose.material.icons.materialPath
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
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
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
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
import kotlin.math.roundToInt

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
    var showSearch by remember { mutableStateOf(false) }
    var showSettings by remember { mutableStateOf(false) }
    var showStats by remember { mutableStateOf(false) }
    var selection by remember { mutableStateOf<WordSelection?>(null) }
    var selectionAnchorY by remember { mutableStateOf<Float?>(null) }
    var showPill by remember { mutableStateOf(false) }
    var isHoldingSelection by remember { mutableStateOf(false) }
    var dragHeartbeat by remember { mutableIntStateOf(0) }
    var lastDwellPos by remember { mutableStateOf(Offset.Zero) }
    var hoveredAction by remember { mutableStateOf<SelectionAction?>(null) }
    val actionBounds = remember { HashMap<SelectionAction, Rect>() }
    var defineWord by remember { mutableStateOf<WordSelection?>(null) }
    var zoomScale by remember { mutableStateOf(1f) }
    var zoomOffset by remember { mutableStateOf(Offset.Zero) }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val dwellSlopPx = with(density) { 8.dp.toPx() }
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { runCatching { app.dictionary } } }

    // Reveal the floating pill only after the reader pauses their finger in place while holding.
    LaunchedEffect(selection != null, isHoldingSelection, dragHeartbeat) {
        if (selection != null && isHoldingSelection && !showPill) {
            delay(300)
            showPill = true
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    fun clearSelection() {
        selection = null
        selectionAnchorY = null
        showPill = false
        isHoldingSelection = false
        hoveredAction = null
        actionBounds.clear()
    }

    BackHandler(enabled = selection != null || zoomScale > 1.01f) {
        if (selection != null) clearSelection()
        else {
            zoomScale = 1f
            zoomOffset = Offset.Zero
        }
    }

    val view = LocalView.current
    DisposableEffect(overlay) {
        val window = (view.context as? Activity)?.window
        val insets = window?.let { WindowCompat.getInsetsController(it, view) }
        insets?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (overlay) insets?.show(WindowInsetsCompat.Type.systemBars()) else insets?.hide(WindowInsetsCompat.Type.systemBars())
        onDispose { if (!overlay) insets?.show(WindowInsetsCompat.Type.systemBars()) }
    }

    if (controller.failed) {
        Column(
            Modifier.fillMaxSize().background(settings.background).padding(24.dp),
            Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            Alignment.CenterHorizontally,
        ) {
            Text("This book could not be opened", color = settings.text, textAlign = TextAlign.Center)
            Button(onClose) { Text("Back") }
        }
        return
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
    fun leave() = controller.pauseReading(position)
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

    val style = remember(settings) {
        TextStyle(
            color = settings.text,
            fontFamily = Libron,
            fontSize = settings.fontSize.sp,
            lineHeight = (settings.fontSize * settings.lineHeight).sp,
            textAlign = if (settings.justify) TextAlign.Justify else TextAlign.Start,
            // Untrimmed leading keeps paragraph gaps at line spacing plus paragraph spacing, as in Moon+.
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
        )
    }
    // Page text keeps Libron's weights like other readers do, even with the system Bold text setting on.
    val pageFonts = remember(context) {
        val config = Configuration(context.resources.configuration)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) config.fontWeightAdjustment = 0
        createFontFamilyResolver(context.createConfigurationContext(config))
    }
    val bars = WindowInsets.systemBarsIgnoringVisibility.union(WindowInsets.displayCutout).asPaddingValues()

    fun forwardToAi(sel: WordSelection) {
        val by = book.author?.takeIf { it.isNotBlank() }?.let { " by $it" }.orEmpty()
        val pct = "%.1f%%".format(controller.progress(current) * 100)
        val chapterTitle = controller.chapterTitle(sel.chapter)
        val prompt = buildString {
            append("I'm reading \"${book.title}\"$by, currently at \"$chapterTitle\" (chapter ${sel.chapter + 1} of ${controller.chapterCount}, $pct). ")
            append("Explain \"${sel.word}\" using ONLY information introduced up to this point in the book. ")
            append("Do NOT reveal, hint at, or foreshadow anything from later chapters.\n\n")
            append("Context:\n\"${sel.paragraph.take(600)}\"")
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, prompt)
        }
        runCatching { context.startActivity(Intent.createChooser(intent, "Ask AI")) }
    }

    fun executeAction(action: SelectionAction, sel: WordSelection) {
        when (action) {
            SelectionAction.Define -> defineWord = sel
            SelectionAction.AskAi -> forwardToAi(sel)
            SelectionAction.Copy -> {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Quire", sel.word))
            }
        }
        clearSelection()
    }

    val hitSlopPx = with(density) { 14.dp.toPx() }
    fun actionAt(rootPos: Offset): SelectionAction? =
        actionBounds.entries.firstOrNull { (_, rect) ->
            rootPos.x in (rect.left - hitSlopPx)..(rect.right + hitSlopPx) &&
                rootPos.y in (rect.top - hitSlopPx)..(rect.bottom + hitSlopPx)
        }?.key

    Box(
        Modifier.fillMaxSize().background(settings.background)
            .onSizeChanged { viewportSize = it }
            .pointerInput(controller) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    controller.onActivity()
                }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    var multiTouch = false
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val pressed = event.changes.count { it.pressed }
                        if (pressed >= 2) {
                            multiTouch = true
                            val zoom = event.calculateZoom()
                            val pan = event.calculatePan()
                            val nextScale = (zoomScale * zoom).coerceIn(1f, 4f)
                            if (nextScale <= 1.01f) {
                                zoomScale = 1f
                                zoomOffset = Offset.Zero
                            } else {
                                val maxX = viewportSize.width * (nextScale - 1f) / 2f
                                val maxY = viewportSize.height * (nextScale - 1f) / 2f
                                zoomScale = nextScale
                                zoomOffset = Offset(
                                    (zoomOffset.x + pan.x).coerceIn(-maxX, maxX),
                                    (zoomOffset.y + pan.y).coerceIn(-maxY, maxY),
                                )
                            }
                            event.changes.forEach { it.consume() }
                        } else if (multiTouch) {
                            // Keep consuming until every finger lifts so releasing a pinch never scrolls.
                            event.changes.forEach { it.consume() }
                        } else if (zoomScale > 1.01f && pressed == 1) {
                            val pan = event.calculatePan()
                            if (pan != Offset.Zero) {
                                val maxX = viewportSize.width * (zoomScale - 1f) / 2f
                                val maxY = viewportSize.height * (zoomScale - 1f) / 2f
                                zoomOffset = Offset(
                                    (zoomOffset.x + pan.x).coerceIn(-maxX, maxX),
                                    (zoomOffset.y + pan.y).coerceIn(-maxY, maxY),
                                )
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
    ) {
        CompositionLocalProvider(LocalFontFamilyResolver provides pageFonts) {
            LazyColumn(
                state = listState,
                userScrollEnabled = zoomScale <= 1.01f,
                // Padding outside the list clips scrolling text to a band clear of the hidden bars and camera cutout.
                modifier = Modifier.fillMaxSize()
                    .graphicsLayer(
                        scaleX = zoomScale,
                        scaleY = zoomScale,
                        translationX = zoomOffset.x,
                        translationY = zoomOffset.y,
                    )
                    .pointerInput(Unit) {
                        detectTapGestures(
                            onTap = {
                                if (selection != null) clearSelection() else overlay = !overlay
                            },
                            onDoubleTap = {
                                if (zoomScale > 1.01f) {
                                    zoomScale = 1f
                                    zoomOffset = Offset.Zero
                                }
                            },
                        )
                    }
                    .padding(
                        top = bars.calculateTopPadding() + 32.dp,
                        bottom = bars.calculateBottomPadding() + 45.dp,
                    ),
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
                            onTap = { _, _ ->
                                if (selection != null) clearSelection() else overlay = !overlay
                            },
                            onLink = onLink,
                            onSelectStart = { text, offset, lineTopRootY, rootPos ->
                                wordAt(text, offset, chapter.index, i)?.let {
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    overlay = false
                                    selection = it
                                    selectionAnchorY = lineTopRootY
                                    showPill = false
                                    isHoldingSelection = true
                                    lastDwellPos = rootPos
                                    dragHeartbeat++
                                    hoveredAction = null
                                    it
                                }
                            },
                            onSelectDrag = { anchor, text, offset, lineTopRootY, rootPos ->
                                val hit = if (showPill) actionAt(rootPos) else null
                                if (hit != null) {
                                    if (hoveredAction != hit) {
                                        hoveredAction = hit
                                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                } else {
                                    hoveredAction = null
                                    if (!showPill && (rootPos - lastDwellPos).getDistance() > dwellSlopPx) {
                                        lastDwellPos = rootPos
                                        dragHeartbeat++
                                    }
                                    if (offset != null) {
                                        wordAt(text, offset, chapter.index, i)?.let { cur ->
                                            val start = minOf(anchor.range.start, cur.range.start)
                                            val end = maxOf(anchor.range.end, cur.range.end)
                                            val next = anchor.copy(word = text.substring(start, end), range = TextRange(start, end))
                                            if (selection?.range != next.range) {
                                                selection = next
                                                if (!showPill) selectionAnchorY = lineTopRootY
                                            }
                                        }
                                    }
                                }
                            },
                            onSelectEnd = {
                                isHoldingSelection = false
                                val act = hoveredAction
                                val sel = selection
                                hoveredAction = null
                                if (showPill && act != null && sel != null) {
                                    executeAction(act, sel)
                                } else if (sel != null && !showPill) {
                                    showPill = true
                                }
                            },
                        )
                    }
                }
            }
        }

        val activeSel = selection
        val topSafe = with(density) { (bars.calculateTopPadding() + 16.dp).toPx() }
        val pillOffsetPx = with(density) { 68.dp.toPx() }
        val belowOffsetPx = with(density) { 48.dp.toPx() }
        val anchorY = selectionAnchorY ?: (viewportSize.height * 0.5f)
        val placeAbove = anchorY - pillOffsetPx > topSafe
        val pillY = if (placeAbove) {
            (anchorY - pillOffsetPx).roundToInt()
        } else {
            (anchorY + belowOffsetPx).roundToInt().coerceAtMost((viewportSize.height - pillOffsetPx).roundToInt().coerceAtLeast(0))
        }
        val pivot = if (placeAbove) TransformOrigin(0.5f, 1f) else TransformOrigin(0.5f, 0f)
        AnimatedVisibility(
            visible = activeSel != null && showPill,
            modifier = Modifier.align(Alignment.TopCenter).offset { IntOffset(0, pillY) },
            enter = scaleIn(spring(dampingRatio = 0.72f, stiffness = 460f), initialScale = 0.80f, transformOrigin = pivot) + fadeIn(tween(150)),
            exit = scaleOut(tween(120), targetScale = 0.86f, transformOrigin = pivot) + fadeOut(tween(120)),
        ) {
            val sel = activeSel ?: return@AnimatedVisibility
            val singleWord = sel.word.none { it.isWhitespace() }
            val actions = if (singleWord) listOf(SelectionAction.Define, SelectionAction.AskAi, SelectionAction.Copy)
            else listOf(SelectionAction.AskAi, SelectionAction.Copy)
            val localBounds = remember { HashMap<SelectionAction, Rect>() }
            DisposableEffect(singleWord) {
                if (!singleWord) {
                    actionBounds.remove(SelectionAction.Define)
                    localBounds.remove(SelectionAction.Define)
                }
                onDispose { actionBounds.clear() }
            }
            val targetRect = hoveredAction?.let { localBounds[it] }
            val indicatorX by animateFloatAsState(
                targetValue = targetRect?.left ?: 0f,
                animationSpec = spring(dampingRatio = 0.78f, stiffness = 520f),
                label = "pillIndicatorX",
            )
            val indicatorW by animateFloatAsState(
                targetValue = targetRect?.width ?: 0f,
                animationSpec = spring(dampingRatio = 0.78f, stiffness = 520f),
                label = "pillIndicatorW",
            )
            val indicatorAlpha by animateFloatAsState(
                targetValue = if (targetRect != null) 1f else 0f,
                animationSpec = tween(110),
                label = "pillIndicatorAlpha",
            )
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shadowElevation = 8.dp,
            ) {
                Box(Modifier.padding(horizontal = 6.dp, vertical = 4.dp)) {
                    if (indicatorAlpha > 0.01f && indicatorW > 1f) {
                        Box(
                            Modifier
                                .offset { IntOffset(indicatorX.roundToInt(), 0) }
                                .width(with(density) { indicatorW.toDp() })
                                .height(38.dp)
                                .graphicsLayer { alpha = indicatorAlpha }
                                .clip(RoundedCornerShape(19.dp))
                                .background(MaterialTheme.colorScheme.primary),
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        actions.forEach { action ->
                            val active = hoveredAction == action
                            val itemScale by animateFloatAsState(
                                targetValue = if (active) 1.04f else 1f,
                                animationSpec = spring(dampingRatio = 0.75f, stiffness = 500f),
                                label = "pillItemScale",
                            )
                            val label = when (action) {
                                SelectionAction.Define -> "Define"
                                SelectionAction.AskAi -> "Ask AI"
                                SelectionAction.Copy -> "Copy"
                            }
                            Box(
                                Modifier
                                    .height(38.dp)
                                    .clip(RoundedCornerShape(19.dp))
                                    .onGloballyPositioned { coords ->
                                        actionBounds[action] = coords.boundsInRoot()
                                        localBounds[action] = coords.boundsInParent()
                                    }
                                    .clickable { executeAction(action, sel) }
                                    .graphicsLayer {
                                        scaleX = itemScale
                                        scaleY = itemScale
                                    }
                                    .padding(horizontal = 16.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = if (active) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        }
                    }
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
                    if (controller.canUndo) IconButton({ controller.undo(current) }) { Icon(UndoIcon, "Undo jump") }
                    if (controller.canRedo) IconButton({ controller.redo(current) }) { Icon(RedoIcon, "Redo jump") }
                    IconButton({ showSearch = true }) { Icon(Icons.Default.Search, "Search in book") }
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
                    Column(
                        Modifier.weight(1f).clip(MaterialTheme.shapes.medium)
                            .clickable(onClickLabel = "Contents", role = Role.Button) { showToc = true }
                            .padding(vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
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

    if (showSearch) {
        SearchScreen(
            controller = controller,
            current = current,
            onSelect = { hit -> controller.jumpTo(Position(hit.chapter, hit.block, 0), current) },
            onDismiss = { showSearch = false },
        )
    }

    if (showSettings) SettingsSheet(app.settings, settings, onDismiss = { showSettings = false })

    if (showStats) {
        StatsSheet(bookId, app.books, BookOutlook(bookLeft, chapterLeft, wpm, controller.totalWords)) {
            showStats = false
        }
    }

    defineWord?.let { sel ->
        DefinitionSheet(
            word = sel.word,
            app = app,
            onAskAi = {
                forwardToAi(sel)
                defineWord = null
            },
            onDismiss = { defineWord = null },
        )
    }
}

// Kept out of ReaderScreen so reader updates, such as word counts arriving, skip it. Recomposing the
// sheet cancels drags and flings in its list.
@Composable
private fun TocSheet(bookId: Long, controller: ReaderController, current: Position, onDismiss: () -> Unit) {
    Sheet(onDismiss) {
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
    onTap: (String, Int?) -> Unit,
    onLink: (String) -> Unit,
    onSelectStart: (String, Int, Float, Offset) -> WordSelection?,
    onSelectDrag: (WordSelection, String, Int?, Float, Offset) -> Unit,
    onSelectEnd: () -> Unit,
) {
    val spacing = settings.paragraphSpacing.dp
    val margin = Modifier.padding(horizontal = settings.margin.dp)
    when (block) {
        is ReaderBlock.ChapterHeader -> Column(
            margin.fillMaxWidth().padding(top = if (block.chapterIndex > 0) 72.dp else 16.dp, bottom = if (block.title != null) 40.dp else 0.dp),
        ) {
            block.title?.let {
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
                margin.padding(top = spacing * 2, bottom = spacing),
                highlight, onTap, onLink, onSelectStart, onSelectDrag, onSelectEnd,
            )
        }
        is ReaderBlock.Paragraph -> ReaderText(block.text, style, margin.padding(bottom = spacing), highlight, onTap, onLink, onSelectStart, onSelectDrag, onSelectEnd)
        is ReaderBlock.BlockQuote -> {
            val bar = style.color.copy(alpha = 0.3f)
            ReaderText(
                block.text,
                style,
                margin.padding(bottom = spacing)
                    .drawBehind { drawRect(bar, size = Size(3.dp.toPx(), size.height)) }
                    .padding(start = 16.dp),
                highlight, onTap, onLink, onSelectStart, onSelectDrag, onSelectEnd,
            )
        }
        ReaderBlock.Divider -> Box(margin.fillMaxWidth().padding(vertical = spacing * 2), contentAlignment = Alignment.Center) {
            HorizontalDivider(Modifier.width(96.dp), color = style.color.faded)
        }
        is ReaderBlock.Image -> AsyncImage(
            model = EpubImage(zip, block.path),
            contentDescription = block.alt,
            modifier = Modifier.fillMaxWidth().padding(vertical = spacing)
                .let { if (block.aspectRatio != null) it.aspectRatio(block.aspectRatio) else it },
            contentScale = ContentScale.FillWidth,
        )
    }
}

@Composable
private fun ReaderText(
    text: AnnotatedString,
    style: TextStyle,
    modifier: Modifier,
    highlight: TextRange?,
    onTap: (String, Int?) -> Unit,
    onLink: (String) -> Unit,
    onSelectStart: (String, Int, Float, Offset) -> WordSelection?,
    onSelectDrag: (WordSelection, String, Int?, Float, Offset) -> Unit,
    onSelectEnd: () -> Unit,
) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    var rootPos by remember { mutableStateOf(Offset.Zero) }
    val tap by rememberUpdatedState(onTap)
    val link by rememberUpdatedState(onLink)
    val selectStart by rememberUpdatedState(onSelectStart)
    val selectDrag by rememberUpdatedState(onSelectDrag)
    val selectEnd by rememberUpdatedState(onSelectEnd)
    val shown = if (highlight == null) text else remember(text, highlight, style.color) {
        AnnotatedString.Builder(text).apply {
            addStyle(SpanStyle(background = style.color.copy(alpha = 0.2f)), highlight.start, highlight.end)
        }.toAnnotatedString()
    }
    Text(
        shown,
        modifier
            .fillMaxWidth()
            .onGloballyPositioned { rootPos = it.positionInRoot() }
            .pointerInput(text) {
                // Returns the character under the finger, ignoring blank space past a line's end.
                fun offsetAt(x: Float, y: Float): Int? {
                    val l = layout ?: return null
                    if (y < 0f || y > l.size.height) return null
                    val line = l.getLineForVerticalPosition(y)
                    if (x < l.getLineLeft(line) || x > l.getLineRight(line)) return null
                    return l.getOffsetForPosition(Offset(x, y))
                }
                detectTapGestures(
                    onTap = { p ->
                        val offset = offsetAt(p.x, p.y)
                        val target = offset?.let { text.getStringAnnotations(LINK_TAG, it, it).firstOrNull() }
                        if (target != null) link(target.item) else tap(text.text, offset)
                    },
                )
            }
            .pointerInput(text) {
                fun offsetAt(x: Float, y: Float): Int? {
                    val l = layout ?: return null
                    if (y < 0f || y > l.size.height) return null
                    val line = l.getLineForVerticalPosition(y)
                    if (x < l.getLineLeft(line) || x > l.getLineRight(line)) return null
                    return l.getOffsetForPosition(Offset(x, y))
                }
                // Clamps to text bounds so dragging across lines or margins never drops selection.
                fun clampedOffsetAt(x: Float, y: Float): Pair<Int, Float>? {
                    val l = layout ?: return null
                    if (l.lineCount == 0) return null
                    val cy = y.coerceIn(0f, (l.size.height - 1).coerceAtLeast(0).toFloat())
                    val line = l.getLineForVerticalPosition(cy)
                    val left = l.getLineLeft(line)
                    val right = l.getLineRight(line).coerceAtLeast(left)
                    val cx = x.coerceIn(left, right)
                    return l.getOffsetForPosition(Offset(cx, cy)) to (rootPos.y + l.getLineTop(line))
                }
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val longPress = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
                    val l = layout ?: return@awaitEachGesture
                    val startOffset = offsetAt(longPress.position.x, longPress.position.y) ?: return@awaitEachGesture
                    val line = l.getLineForVerticalPosition(longPress.position.y)
                    val startRoot = rootPos + longPress.position
                    val anchor = selectStart(text.text, startOffset, rootPos.y + l.getLineTop(line), startRoot) ?: return@awaitEachGesture
                    longPress.consume()
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            change.consume()
                            selectEnd()
                            break
                        }
                        change.consume()
                        val clamped = clampedOffsetAt(change.position.x, change.position.y)
                        val anchorLineTop = clamped?.second ?: (rootPos.y + l.getLineTop(line))
                        selectDrag(anchor, text.text, clamped?.first, anchorLineTop, rootPos + change.position)
                    }
                }
            },
        style = style,
        onTextLayout = { layout = it },
    )
}

private enum class SelectionAction { Define, AskAi, Copy }

/** A word picked from reader text. */
data class WordSelection(val word: String, val chapter: Int, val block: Int, val range: TextRange, val paragraph: String = "")

fun wordAt(text: String, offset: Int, chapter: Int, block: Int): WordSelection? {
    if (text.isEmpty()) return null
    val at = offset.coerceIn(0, text.length - 1)
    val words = BreakIterator.getWordInstance().apply { setText(text) }
    val end = words.following(at).takeIf { it != BreakIterator.DONE } ?: text.length
    val start = words.previous().takeIf { it != BreakIterator.DONE } ?: 0
    val word = text.substring(start, end)
    if (word.none { it.isLetterOrDigit() }) return null
    return WordSelection(word, chapter, block, TextRange(start, end), text)
}

// List keys pack the chapter index above the block index.
private val LazyListItemInfo.chapter get() = ((key as Long) ushr 32).toInt()
private val LazyListItemInfo.block get() = (key as Long).toInt()

private val UndoIcon = materialIcon(name = "AutoMirrored.Filled.Undo", autoMirror = true) {
    materialPath {
        moveTo(12.5f, 8f)
        curveToRelative(-2.65f, 0f, -5.05f, 0.99f, -6.9f, 2.6f)
        lineTo(2f, 7f)
        verticalLineToRelative(9f)
        horizontalLineToRelative(9f)
        lineToRelative(-3.62f, -3.62f)
        curveToRelative(1.39f, -1.16f, 3.16f, -1.88f, 5.12f, -1.88f)
        curveToRelative(3.54f, 0f, 6.55f, 2.31f, 7.6f, 5.5f)
        lineToRelative(2.37f, -0.78f)
        curveTo(21.08f, 11.03f, 17.15f, 8f, 12.5f, 8f)
        close()
    }
}

private val RedoIcon = materialIcon(name = "AutoMirrored.Filled.Redo", autoMirror = true) {
    materialPath {
        moveTo(18.4f, 10.6f)
        curveTo(16.55f, 8.99f, 14.15f, 8f, 11.5f, 8f)
        curveToRelative(-4.65f, 0f, -8.58f, 3.03f, -9.96f, 7.22f)
        lineTo(3.9f, 16f)
        curveToRelative(1.05f, -3.19f, 4.05f, -5.5f, 7.6f, -5.5f)
        curveToRelative(1.95f, 0f, 3.73f, 0.72f, 5.12f, 1.88f)
        lineTo(13f, 16f)
        horizontalLineToRelative(9f)
        verticalLineTo(7f)
        lineToRelative(-3.6f, 3.6f)
        close()
    }
}
