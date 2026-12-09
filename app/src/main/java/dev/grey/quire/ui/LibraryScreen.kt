package dev.grey.quire.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material.icons.materialIcon
import androidx.compose.material.icons.materialPath
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.input.KeyboardType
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
fun LibraryScreen(repo: BookRepository, onOpen: (Long) -> Unit) {
    val books by repo.books.collectAsStateWithLifecycle(emptyList())
    val syncing by repo.syncing.collectAsStateWithLifecycle()
    val downloading by repo.downloading.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var refreshing by remember { mutableStateOf(false) }
    var showFolders by remember { mutableStateOf(false) }
    var menuFor by remember { mutableStateOf<Book?>(null) }
    var renaming by remember { mutableStateOf<Book?>(null) }
    var deleting by remember { mutableStateOf<Book?>(null) }

    LifecycleResumeEffect(Unit) {
        scope.launch { repo.sync() }
        onPauseOrDispose {}
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            scope.launch { runCatching { repo.addFolder(uri) }.onFailure { snackbar.showSnackbar("Could not watch folder: ${it.message}") } }
        }
    }
    val chooseFolder = { folderPicker.launch(null) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Library") },
                actions = {
                    IconButton(onClick = { showFolders = true }) { Icon(FolderIcon, contentDescription = "Folders") }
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
                    repo.sync()
                    refreshing = false
                }
            },
            modifier = Modifier.fillMaxSize().padding(padding),
        ) {
            LazyVerticalGrid(
                GridCells.Adaptive(104.dp),
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                items(books, key = { it.id }) { book ->
                    Box {
                        val open = {
                            if (!book.isRemote) {
                                onOpen(book.id)
                            } else if (book.id !in downloading) {
                                scope.launch {
                                    repo.download(book)
                                        .onSuccess { onOpen(book.id) }
                                        .onFailure { snackbar.showSnackbar("Could not download ${book.title}") }
                                }
                            }
                        }
                        BookCover(book, repo, Modifier.combinedClickable(onClick = open, onLongClick = { menuFor = book }))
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
                            DropdownMenuItem(text = { Text("Rename") }, onClick = { renaming = book; menuFor = null })
                            DropdownMenuItem(text = { Text("Delete") }, onClick = { deleting = book; menuFor = null })
                        }
                    }
                }
            }
            if (syncing) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
            if (books.isEmpty() && !syncing) {
                Button(onClick = chooseFolder, Modifier.align(Alignment.Center)) { Text("Choose books folder") }
            }
        }
    }

    if (showFolders) {
        val folders by repo.folders.collectAsStateWithLifecycle()
        ModalBottomSheet({ showFolders = false }, Modifier.belowStatusBar()) {
            Column(Modifier.padding(start = 24.dp, end = 12.dp, bottom = 24.dp)) {
                folders.sorted().forEach { folder ->
                    val name by produceState("", folder) { value = repo.folderName(folder) }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        // Picking the folder again grants the write access that sidecars need.
                        if (!remember(folder) { repo.canWrite(folder) }) {
                            TextButton(onClick = { showFolders = false; folderPicker.launch(Uri.parse(folder)) }) { Text("Allow saving") }
                        }
                        TextButton(onClick = { scope.launch { repo.removeFolder(folder) } }) { Text("Remove") }
                    }
                }
                Button(onClick = { showFolders = false; chooseFolder() }, Modifier.padding(top = 8.dp)) { Text("Add folder") }
                ServerSection(repo)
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

@Composable
private fun ServerSection(repo: BookRepository) {
    val server by repo.server.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Text("Server", Modifier.padding(top = 24.dp, bottom = 8.dp), style = MaterialTheme.typography.labelLarge, color = muted)
    server?.let { account ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(account.user, style = MaterialTheme.typography.bodyLarge)
                Text(
                    Uri.parse(account.url).run { host.orEmpty() + path.orEmpty().trimEnd('/') },
                    style = MaterialTheme.typography.bodyMedium,
                    color = muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(onClick = { scope.launch { repo.disconnect() } }) { Text("Disconnect") }
        }
        return
    }
    val url = rememberTextFieldState()
    val token = rememberTextFieldState()
    var error by remember { mutableStateOf<String?>(null) }
    var connecting by remember { mutableStateOf(false) }
    Column(Modifier.padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            url,
            Modifier.fillMaxWidth(),
            placeholder = { Text("https://greyxp1.root.sx/quire") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            lineLimits = TextFieldLineLimits.SingleLine,
        )
        OutlinedSecureTextField(token, Modifier.fillMaxWidth(), placeholder = { Text("Token") })
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
        Button(
            onClick = {
                connecting = true
                error = null
                scope.launch {
                    error = repo.connect(url.text.toString(), token.text.toString())
                    connecting = false
                }
            },
            enabled = url.text.isNotBlank() && token.text.isNotBlank() && !connecting,
        ) { Text("Connect") }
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
