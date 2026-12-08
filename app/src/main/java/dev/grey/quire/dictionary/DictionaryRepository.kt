package dev.grey.quire.dictionary

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.File

private const val ASSET = "dictionary.db"

// The SQLite header holds the generator's content version (user_version), so a changed header
// means the bundled dictionary was rebuilt.
private const val HEADER_BYTES = 100

/** Offline WordNet lookups from the bundled read-only database. */
class DictionaryRepository(private val context: Context) {
    private val dictionary by lazy { Dictionary(SqliteLexicon(open())) }

    /** Copies the database out of the APK ahead of the first lookup. */
    suspend fun prepare() {
        withContext(Dispatchers.IO) { dictionary }
    }

    suspend fun lookup(word: String): Definition = withContext(Dispatchers.IO) { dictionary.lookup(word) }

    private fun open(): SQLiteDatabase {
        val file = File(context.noBackupFilesDir, ASSET)
        val bundled = context.assets.open(ASSET).use { header(DataInputStream(it)) }
        val current = file.takeIf { it.length() >= HEADER_BYTES }?.inputStream()?.use { header(DataInputStream(it)) }
        if (!bundled.contentEquals(current)) {
            val temp = File(file.path + ".tmp")
            context.assets.open(ASSET).use { input -> temp.outputStream().use(input::copyTo) }
            check(temp.renameTo(file)) { "Could not install the dictionary" }
        }
        return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
    }

    private fun header(input: DataInputStream) = ByteArray(HEADER_BYTES).also(input::readFully)
}

private class SqliteLexicon(private val db: SQLiteDatabase) : Lexicon {
    override fun senses(word: String) = db.rawQuery(SENSES_SQL, arrayOf(word)).use { c ->
        List(c.count) {
            c.moveToNext()
            SenseRow(c.getString(0), c.getString(1), c.getString(2), c.getString(3))
        }
    }

    override fun exceptions(form: String) = db.rawQuery(EXCEPTIONS_SQL, arrayOf(form)).use { c ->
        List(c.count) {
            c.moveToNext()
            c.getString(0) to c.getString(1)
        }
    }
}
