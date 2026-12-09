package dev.grey.quire.ui

import android.net.Uri
import android.text.format.DateUtils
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.materialIcon
import androidx.compose.material.icons.materialPath
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import dev.grey.quire.data.Book
import dev.grey.quire.data.BookRepository
import kotlinx.coroutines.launch

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(repo: BookRepository, onOpen: (Long) -> Unit) {
    val books by repo.books.collectAsStateWithLifecycle(emptyList())
    val syncing by repo.syncing.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var importing by remember { mutableIntStateOf(0) }
    var refreshing by remember { mutableStateOf(false) }
    var showFolders by remember { mutableStateOf(false) }
    var menuFor by remember { mutableStateOf<Book?>(null) }
    var renaming by remember { mutableStateOf<Book?>(null) }
    var deleting by remember { mutableStateOf<Book?>(null) }

    LifecycleResumeEffect(Unit) {
        scope.launch { repo.sync() }
        onPauseOrDispose {}
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        uris.forEach { uri ->
            scope.launch {
                importing++
                runCatching { repo.import(uri) }.onFailure { snackbar.showSnackbar("Could not import: ${it.message}") }
                importing--
            }
        }
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            scope.launch { runCatching { repo.addFolder(uri) }.onFailure { snackbar.showSnackbar("Could not watch folder: ${it.message}") } }
        }
    }
    val importFile = { filePicker.launch(arrayOf("application/epub+zip", "application/octet-stream")) }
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
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 12.dp)) {
                items(books, key = { it.id }) { book ->
                    Box {
                        BookRow(
                            book,
                            repo,
                            Modifier.combinedClickable(onClick = { onOpen(book.id) }, onLongClick = { menuFor = book }),
                        )
                        DropdownMenu(expanded = menuFor?.id == book.id, onDismissRequest = { menuFor = null }) {
                            DropdownMenuItem(text = { Text("Rename") }, onClick = { renaming = book; menuFor = null })
                            DropdownMenuItem(text = { Text("Delete") }, onClick = { deleting = book; menuFor = null })
                        }
                    }
                }
            }
            if (syncing || importing > 0) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
            if (books.isEmpty() && !syncing && importing == 0) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Button(onClick = chooseFolder) { Text("Choose books folder") }
                    TextButton(onClick = importFile) { Text("Import file") }
                }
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
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { showFolders = false; chooseFolder() }) { Text("Add folder") }
                    TextButton(onClick = { showFolders = false; importFile() }) { Text("Import file") }
                }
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
private fun BookRow(book: Book, repo: BookRepository, modifier: Modifier) {
    Row(
        modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val coverModifier = Modifier.size(52.dp, 78.dp).clip(RoundedCornerShape(4.dp))
        val cover = repo.coverFile(book)
        if (cover != null) {
            AsyncImage(cover, null, coverModifier, contentScale = ContentScale.Crop)
        } else {
            Box(coverModifier.background(MaterialTheme.colorScheme.surfaceContainerHighest))
        }
        Spacer(Modifier.width(16.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(book.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            book.author?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
            Spacer(Modifier.height(2.dp))
            val read = book.lastReadAt?.let { DateUtils.getRelativeTimeSpanString(it).toString() }
            Text(
                listOfNotNull("${(book.progress * 100).toInt()}%", read).joinToString("    "),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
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
