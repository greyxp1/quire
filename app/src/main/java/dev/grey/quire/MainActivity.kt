package dev.grey.quire

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.grey.quire.ui.LibraryScreen
import dev.grey.quire.ui.QuireTheme
import dev.grey.quire.ui.ReaderScreen

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as QuireApp).container
        setContent {
            val settings by container.settings.settings.collectAsStateWithLifecycle(null)
            val current = settings ?: return@setContent
            QuireTheme(current) {
                var openBook by rememberSaveable { mutableStateOf<Long?>(null) }
                val bookId = openBook
                if (bookId == null) {
                    LibraryScreen(container.books, onOpen = { openBook = it })
                } else {
                    BackHandler { openBook = null }
                    ReaderScreen(bookId, container, current, onClose = { openBook = null })
                }
            }
        }
    }
}
