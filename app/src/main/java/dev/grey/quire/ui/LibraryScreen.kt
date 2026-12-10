package dev.grey.quire.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.materialIcon
import androidx.compose.material.icons.materialPath
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.grey.quire.data.Book
import dev.grey.quire.data.BookRepository
import dev.grey.quire.data.isRemote
import kotlinx.coroutines.launch

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(repo: BookRepository, folder: String?, onFolderChange: (String?) -> Unit, onOpen: (Long) -> Unit) {
    val loadedBooks by repo.books.collectAsStateWithLifecycle(null)
    val books = loadedBooks.orEmpty()
    val syncing by repo.syncing.collectAsStateWithLifecycle()
    val downloading by repo.downloading.collectAsStateWithLifecycle()
    val server by repo.server.collectAsStateWithLifecycle()
    val level = remember(books, folder) { libraryLevel(books, folder) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var refreshing by remember { mutableStateOf(false) }
    var showFolders by remember { mutableStateOf(false) }
    var menuFor by remember { mutableStateOf<Book?>(null) }
    var renaming by remember { mutableStateOf<Book?>(null) }
    var deleting by remember { mutableStateOf<Book?>(null) }
    // Only the last undownloaded book tapped opens once downloaded.
    var lastTapped by remember { mutableStateOf<Long?>(null) }

    BackHandler(enabled = folder != null) { onFolderChange(parentFolder(folder!!)) }
    LaunchedEffect(loadedBooks, folder, syncing) {
        val current = loadedBooks ?: return@LaunchedEffect
        if (folder != null && level.folders.isEmpty() && level.books.isEmpty() && (current.isNotEmpty() || !syncing)) {
            onFolderChange(parentFolder(folder))
        }
    }

    LifecycleResumeEffect(Unit) {
        scope.launch { repo.sync() }
        onPauseOrDispose {}
    }
    LaunchedEffect(repo) { repo.messages.collect { snackbar.showSnackbar(it) } }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            scope.launch { runCatching { repo.addFolder(uri) }.onFailure { snackbar.showSnackbar("Could not watch this folder") } }
        }
    }
    val chooseFolder = { folderPicker.launch(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    AnimatedContent(
                        targetState = folder?.substringAfterLast('/') ?: "Library",
                        transitionSpec = { fadeIn(tween(180)) togetherWith fadeOut(tween(120)) },
                        label = "libraryTitle",
                    ) { title ->
                        Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = {
                    if (folder != null) {
                        IconButton(onClick = { onFolderChange(parentFolder(folder)) }) {
                            Icon(BackIcon, contentDescription = "Back")
                        }
                    }
                },
                actions = {
                    if (folder == null) {
                        IconButton(onClick = { showFolders = true }) { Icon(FolderIcon, contentDescription = "Folders") }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                scope.launch {
                    refreshing = true
                    val error = repo.refresh()
                    refreshing = false
                    error?.let { snackbar.showSnackbar(it) }
                }
            },
            modifier = Modifier.fillMaxSize().padding(padding),
        ) {
            AnimatedContent(
                targetState = folder,
                transitionSpec = {
                    val deeper = folderDepth(targetState) > folderDepth(initialState)
                    val offset = { size: Int -> if (deeper) size / 6 else -size / 6 }
                    (slideInHorizontally(tween(220), offset) + fadeIn(tween(220))) togetherWith
                        (slideOutHorizontally(tween(180)) { -offset(it) } + fadeOut(tween(140)))
                },
                modifier = Modifier.fillMaxSize(),
                label = "libraryFolder",
            ) { visibleFolder ->
                val visibleLevel = remember(books, visibleFolder) { libraryLevel(books, visibleFolder) }
                LazyVerticalGrid(
                    GridCells.Adaptive(104.dp),
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    items(visibleLevel.folders, key = { "folder:${it.path}" }) { sub ->
                        FolderCard(sub, repo, onClick = { onFolderChange(sub.path) })
                    }
                    items(visibleLevel.books, key = { it.id }) { book ->
                        val open = {
                            if (!book.isRemote) {
                                onOpen(book.id)
                            } else {
                                lastTapped = book.id
                                if (book.id !in downloading) scope.launch {
                                    repo.download(book)
                                        .onSuccess { if (lastTapped == book.id) onOpen(book.id) }
                                        .onFailure { snackbar.showSnackbar("Could not download ${book.title}") }
                                }
                            }
                        }
                        Column(
                            Modifier.combinedClickable(onClick = open, onLongClick = { menuFor = book }.takeUnless { book.isRemote }),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box {
                                BookCover(book, repo, Modifier)
                                if (book.isRemote) {
                                    Box(
                                        Modifier.align(Alignment.BottomEnd).padding(6.dp).size(24.dp)
                                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.8f), CircleShape),
                                        Alignment.Center,
                                    ) {
                                        if (book.id in downloading) {
                                            CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                                        } else {
                                            Icon(DownloadIcon, contentDescription = "Download", Modifier.size(16.dp))
                                        }
                                    }
                                }
                                DropdownMenu(expanded = menuFor?.id == book.id, onDismissRequest = { menuFor = null }) {
                                    if (book.serverId != null) {
                                        DropdownMenuItem(text = { Text("Remove download") }, onClick = {
                                            scope.launch { repo.removeDownload(book) }
                                            menuFor = null
                                        })
                                    } else {
                                        DropdownMenuItem(text = { Text("Rename") }, onClick = { renaming = book; menuFor = null })
                                        DropdownMenuItem(text = { Text("Delete") }, onClick = { deleting = book; menuFor = null })
                                    }
                                }
                            }
                            Text(
                                book.title,
                                style = MaterialTheme.typography.labelMedium,
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.alpha(if (book.isRemote) 0.6f else 1f),
                            )
                        }
                    }
                }
            }
            if (syncing && !refreshing) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
            if (loadedBooks != null && books.isEmpty() && !syncing) {
                Column(Modifier.align(Alignment.Center), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
                    Button(onClick = chooseFolder) { Text("Choose books folder") }
                    if (server == null) OutlinedButton(onClick = { showFolders = true }) { Text("Sign in to server") }
                }
            }
        }
    }

    if (showFolders) {
        val folders by repo.folders.collectAsStateWithLifecycle()
        Sheet({ showFolders = false }) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 12.dp, bottom = 24.dp)) {
                SectionHeader("Folders") {
                    TextButton(onClick = { showFolders = false; chooseFolder() }) { Text("Add") }
                }
                folders.sorted().forEach { folder ->
                    val name by produceState("", folder) { value = repo.folderName(folder) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                        // Picking the folder again grants the write access that sidecars need.
                        if (!remember(folder) { repo.canWrite(folder) }) {
                            TextButton(onClick = { showFolders = false; folderPicker.launch(Uri.parse(folder)) }) { Text("Allow saving") }
                        }
                        TextButton(onClick = { scope.launch { repo.removeFolder(folder) } }) { Text("Remove") }
                    }
                }
                HorizontalDivider(Modifier.padding(top = 16.dp, end = 12.dp, bottom = 8.dp))
                ServerSection(repo, onSignedIn = { showFolders = false })
            }
        }
    }

    renaming?.let { book ->
        var title by remember(book.id) { mutableStateOf(book.title) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Rename") },
            text = { OutlinedTextField(title, { title = it }, singleLine = true) },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch { repo.dao.rename(book.id, title.trim()) }
                        renaming = null
                    },
                    enabled = title.isNotBlank(),
                ) { Text("Save") }
            },
        )
    }

    deleting?.let { book ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${book.title}?") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch { repo.delete(book) }
                    deleting = null
                }) { Text("Delete") }
            },
        )
    }
}

/** Keeps headings the same height whether or not they carry an action, so sections line up. */
@Composable
fun SectionHeader(title: String, action: @Composable () -> Unit = {}) {
    Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
        action()
    }
}

@Composable
private fun BookCover(book: Book, repo: BookRepository, clickable: Modifier) {
    val modifier = Modifier.fillMaxWidth().aspectRatio(2f / 3f).clip(RoundedCornerShape(6.dp)).then(clickable)
        .alpha(if (book.isRemote) 0.6f else 1f)
    val cover = repo.coverFile(book)
    if (cover != null) {
        AsyncImage(cover, book.title, modifier, contentScale = ContentScale.Crop)
    } else {
        Box(modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest).padding(12.dp), Alignment.Center) {
            Text(
                book.title,
                style = MaterialTheme.typography.titleSmall,
                textAlign = TextAlign.Center,
                maxLines = 6,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private data class LibraryFolder(val name: String, val path: String, val books: List<Book>)

private data class LibraryLevel(val folders: List<LibraryFolder>, val books: List<Book>)

private fun parentFolder(folder: String) = folder.substringBeforeLast('/', "").ifEmpty { null }

private fun folderDepth(folder: String?) = if (folder == null) 0 else folder.count { it == '/' } + 1

/** Groups [books] into the direct subfolders and books visible at [folder]. */
private fun libraryLevel(books: List<Book>, folder: String?): LibraryLevel {
    val prefix = folder?.let { "$it/" } ?: ""
    val direct = mutableListOf<Book>()
    val grouped = LinkedHashMap<String, MutableList<Book>>()
    for (book in books) {
        val dir = book.folder
        when {
            dir == folder -> direct += book
            dir != null && (folder == null || dir.startsWith(prefix)) -> {
                val child = dir.removePrefix(prefix).substringBefore('/')
                grouped.getOrPut(child) { mutableListOf() } += book
            }
        }
    }
    val folders = grouped.entries
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.key })
        .map { (name, items) -> LibraryFolder(name, "$prefix$name", items) }
    return LibraryLevel(folders, direct)
}

@Composable
private fun FolderCard(folder: LibraryFolder, repo: BookRepository, onClick: () -> Unit) {
    val shape = RoundedCornerShape(6.dp)
    val previews = remember(folder.books) { folder.books.take(4) }
    Column(Modifier.clickable(onClick = onClick), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(2f / 3f)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceContainerLow)
                .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
                .padding(8.dp),
        ) {
            when (previews.size) {
                1 -> FolderCoverCell(previews[0], repo, Modifier.fillMaxSize())
                2 -> Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    FolderCoverCell(previews[0], repo, Modifier.weight(1f).fillMaxHeight())
                    FolderCoverCell(previews[1], repo, Modifier.weight(1f).fillMaxHeight())
                }
                3 -> Row(Modifier.fillMaxSize(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    FolderCoverCell(previews[0], repo, Modifier.weight(1f).fillMaxHeight())
                    Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        FolderCoverCell(previews[1], repo, Modifier.weight(1f).fillMaxWidth())
                        FolderCoverCell(previews[2], repo, Modifier.weight(1f).fillMaxWidth())
                    }
                }
                else -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    for (row in 0..1) {
                        Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                            for (col in 0..1) {
                                FolderCoverCell(previews[row * 2 + col], repo, Modifier.weight(1f).fillMaxHeight())
                            }
                        }
                    }
                }
            }
        }
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                folder.name,
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${folder.books.size}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface.faded,
            )
        }
    }
}

@Composable
private fun FolderCoverCell(book: Book, repo: BookRepository, modifier: Modifier) {
    val cell = modifier.clip(RoundedCornerShape(3.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)
    val cover = repo.coverFile(book)
    if (cover != null) {
        AsyncImage(cover, book.title, cell.alpha(if (book.isRemote) 0.6f else 1f), contentScale = ContentScale.Crop)
    } else {
        Box(cell)
    }
}

private val BackIcon = materialIcon(name = "AutoMirrored.Filled.ArrowBack", autoMirror = true) {
    materialPath {
        moveTo(20f, 11f)
        horizontalLineTo(7.83f)
        lineToRelative(5.59f, -5.59f)
        lineTo(12f, 4f)
        lineToRelative(-8f, 8f)
        lineToRelative(8f, 8f)
        lineToRelative(1.41f, -1.41f)
        lineTo(7.83f, 13f)
        horizontalLineTo(20f)
        verticalLineToRelative(-2f)
        close()
    }
}

private val DownloadIcon = materialIcon(name = "Filled.Download") {
    materialPath {
        moveTo(5f, 20f)
        horizontalLineToRelative(14f)
        verticalLineToRelative(-2f)
        horizontalLineTo(5f)
        close()
        moveTo(19f, 9f)
        horizontalLineToRelative(-4f)
        verticalLineTo(3f)
        horizontalLineTo(9f)
        verticalLineToRelative(6f)
        horizontalLineTo(5f)
        lineToRelative(7f, 7f)
        close()
    }
}

private val FolderIcon = materialIcon(name = "Filled.Folder") {
    materialPath {
        moveTo(10f, 4f)
        horizontalLineTo(4f)
        curveToRelative(-1.1f, 0f, -1.99f, 0.9f, -1.99f, 2f)
        lineTo(2f, 18f)
        curveToRelative(0f, 1.1f, 0.9f, 2f, 2f, 2f)
        horizontalLineToRelative(16f)
        curveToRelative(1.1f, 0f, 2f, -0.9f, 2f, -2f)
        verticalLineTo(8f)
        curveToRelative(0f, -1.1f, -0.9f, -2f, -2f, -2f)
        horizontalLineToRelative(-8f)
        lineToRelative(-2f, -2f)
        close()
    }
}
