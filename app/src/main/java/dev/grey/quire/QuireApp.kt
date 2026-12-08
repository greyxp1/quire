package dev.grey.quire

import android.app.Application
import android.content.Context
import androidx.room.Room
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import dev.grey.quire.data.BookRepository
import dev.grey.quire.data.MIGRATION_1_2
import dev.grey.quire.data.MIGRATION_2_3
import dev.grey.quire.data.QuireDatabase
import dev.grey.quire.data.SettingsStore
import dev.grey.quire.dictionary.DictionaryRepository
import dev.grey.quire.epub.EpubImageFetcher
import dev.grey.quire.epub.EpubImageKeyer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob

class AppContainer(context: Context) {
    val database = Room.databaseBuilder(context, QuireDatabase::class.java, "quire.db").addMigrations(MIGRATION_1_2, MIGRATION_2_3).build()
    val settings = SettingsStore(context)
    val books = BookRepository(context, database.books(), settings)
    val dictionary = DictionaryRepository(context)

    /** Outlives screens so position saves on exit still complete. */
    val scope = CoroutineScope(SupervisorJob())
}

class QuireApp : Application(), SingletonImageLoader.Factory {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.books.resumeIndexing()
    }

    override fun newImageLoader(context: PlatformContext) = ImageLoader.Builder(context)
        .components {
            add(EpubImageFetcher.Factory())
            add(EpubImageKeyer())
        }
        .build()
}
