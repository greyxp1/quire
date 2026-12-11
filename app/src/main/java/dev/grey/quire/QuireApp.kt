package dev.grey.quire

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import dev.grey.quire.data.BookRepository
import dev.grey.quire.data.MIGRATION_1_2
import dev.grey.quire.data.MIGRATION_2_3
import dev.grey.quire.data.MIGRATION_3_4
import dev.grey.quire.data.MIGRATION_4_5
import dev.grey.quire.data.MIGRATION_5_6
import dev.grey.quire.data.QuireDatabase
import dev.grey.quire.data.SettingsStore
import dev.grey.quire.dictionary.openDictionary
import dev.grey.quire.epub.entryStream
import dev.grey.quire.ui.LibraryScreen
import dev.grey.quire.ui.QuireTheme
import dev.grey.quire.ui.ReaderScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okio.Buffer
import java.util.zip.ZipFile

class QuireApp : Application(), SingletonImageLoader.Factory {
    /** Outlives screens so imports and position saves on exit still complete. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val database by lazy {
        Room.databaseBuilder(this, QuireDatabase::class.java, "quire.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
            .build()
    }
    val settings by lazy { SettingsStore(this) }
    val books by lazy { BookRepository(this, database.dao(), settings, scope) }

    /** Opening copies the database out of the APK, so first use belongs off the main thread. */
    val dictionary by lazy { openDictionary(this) }

    override fun onCreate() {
        super.onCreate()
        books.resumeIndexing()
    }

    override fun newImageLoader(context: PlatformContext) = ImageLoader.Builder(context)
        .components {
            add(Keyer<EpubImage> { data, _ -> "${data.zip.name}!${data.path}" })
            add(
                Fetcher.Factory<EpubImage> { data, options, _ ->
                    Fetcher {
                        val buffer = data.zip.entryStream(data.path)?.use { Buffer().readFrom(it) } ?: error("Missing image ${data.path}")
                        SourceFetchResult(ImageSource(buffer, options.fileSystem), null, DataSource.DISK)
                    }
                },
            )
        }
        .build()
}

/** An image inside an open EPUB, read straight from the zip on demand. */
data class EpubImage(val zip: ZipFile, val path: String)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as QuireApp
        setContent {
            val settings by app.settings.settings.collectAsStateWithLifecycle()
            QuireTheme(settings) {
                var openBook by rememberSaveable { mutableStateOf<Long?>(null) }
                var currentFolder by rememberSaveable { mutableStateOf<String?>(null) }
                AnimatedContent(
                    targetState = openBook,
                    transitionSpec = {
                        if (targetState != null) {
                            (scaleIn(tween(220), initialScale = 0.94f) + fadeIn(tween(220))) togetherWith fadeOut(tween(150))
                        } else {
                            fadeIn(tween(200)) togetherWith (scaleOut(tween(180), targetScale = 0.94f) + fadeOut(tween(180)))
                        }
                    },
                    label = "bookTransition",
                ) { bookId ->
                    if (bookId == null) {
                        LibraryScreen(app.books, folder = currentFolder, onFolderChange = { currentFolder = it }, onOpen = { openBook = it })
                    } else {
                        BackHandler { openBook = null }
                        ReaderScreen(bookId, app, settings, onClose = { openBook = null })
                    }
                }
            }
        }
    }
}
