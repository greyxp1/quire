package dev.grey.quire.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.Update
import androidx.room.Upsert
import androidx.room.migration.Migration
import kotlinx.coroutines.flow.Flow

/**
 * [sourceUri] is the watched-folder document this book was imported from. [serverId] marks a book from the
 * Quire server, whose downloaded EPUB has hash [serverHash] and whose undownloaded placeholder shows the
 * server cover with hash [serverCoverHash]. [stateDirty] marks reading not yet sent to the server, and
 * [serverStateAt] is the server's stamp for the reading state last exchanged with it.
 */
@Entity(tableName = "books", indices = [Index("sourceUri")])
data class Book(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val title: String,
    val author: String?,
    val fileName: String,
    val coverFile: String?,
    val chapterCount: Int,
    val totalWords: Long? = null,
    val chapterIndex: Int = 0,
    val blockIndex: Int = 0,
    val scrollOffset: Int = 0,
    val progress: Float = 0f,
    val addedAt: Long,
    val lastReadAt: Long? = null,
    val sourceUri: String? = null,
    @ColumnInfo(defaultValue = "0") val sourceModifiedAt: Long = 0,
    @ColumnInfo(defaultValue = "0") val sourceSize: Long = 0,
    val serverId: String? = null,
    val serverHash: String? = null,
    val serverCoverHash: String? = null,
    @ColumnInfo(defaultValue = "0") val stateDirty: Boolean = false,
    val serverStateAt: Long? = null,
    val folder: String? = null,
)

/** A server book that is only a cover in the library until it is downloaded. */
val Book.isRemote get() = serverId != null && serverHash == null

/** One spine item. [byteSize] is the uncompressed entry size and estimates length until [wordCount] is indexed. */
@Entity(tableName = "chapters", primaryKeys = ["bookId", "chapterIndex"])
data class Chapter(
    val bookId: Long,
    val chapterIndex: Int,
    val href: String,
    val title: String?,
    val byteSize: Long,
    val wordCount: Int? = null,
)

@Entity(tableName = "toc", primaryKeys = ["bookId", "position"])
data class TocEntry(
    val bookId: Long,
    val position: Int,
    val title: String,
    val depth: Int,
    val chapterIndex: Int,
    val fragment: String?,
)

/**
 * One book's reading on one reading day as defined by [dev.grey.quire.stats.readingDay]. [activeMs]
 * excludes idle pauses, and [wordsRead] with [readingMs] covers only natural forward reading at a
 * plausible speed, which is what speed estimates use.
 */
@Entity(
    tableName = "reading_sessions",
    foreignKeys = [ForeignKey(Book::class, ["id"], ["bookId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("bookId")],
)
data class ReadingSession(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val bookId: Long,
    val startedAt: Long,
    val endedAt: Long,
    val activeMs: Long,
    val readingMs: Long,
    val wordsRead: Long,
    val startChapter: Int,
    val endChapter: Int,
)

data class SpeedSample(val words: Long, val ms: Long)

data class ReadingTotals(val activeMs: Long, val readingMs: Long, val wordsRead: Long, val books: Int)

@Dao
interface BookDao {
    @Query("SELECT * FROM books ORDER BY COALESCE(lastReadAt, addedAt) DESC")
    fun books(): Flow<List<Book>>

    @Query("SELECT * FROM books WHERE id = :id")
    suspend fun book(id: Long): Book?

    @Query("SELECT * FROM chapters WHERE bookId = :bookId ORDER BY chapterIndex")
    fun chapters(bookId: Long): Flow<List<Chapter>>

    @Query("SELECT * FROM toc WHERE bookId = :bookId ORDER BY position")
    suspend fun toc(bookId: Long): List<TocEntry>

    @Query("SELECT * FROM books WHERE sourceUri IS NOT NULL")
    suspend fun sourcedBooks(): List<Book>

    @Query("SELECT COALESCE(SUM(byteSize), 0) FROM chapters WHERE bookId = :bookId")
    suspend fun bookBytes(bookId: Long): Long

    @Query("SELECT * FROM books WHERE serverId IS NOT NULL")
    suspend fun serverBooks(): List<Book>

    @Query("SELECT id FROM books WHERE totalWords IS NULL AND (serverId IS NULL OR serverHash IS NOT NULL)")
    suspend fun unindexedBooks(): List<Long>

    @Insert
    suspend fun insert(book: Book): Long

    @Insert
    suspend fun insert(chapters: List<Chapter>, toc: List<TocEntry>)

    @Transaction
    suspend fun insertBook(book: Book, chapters: List<Chapter>, toc: List<TocEntry>): Long {
        val id = insert(book)
        insert(chapters.map { it.copy(bookId = id) }, toc.map { it.copy(bookId = id) })
        return id
    }

    @Update
    suspend fun update(book: Book)

    // Only undownloaded books change, so a download finishing meanwhile keeps its EPUB's cover.
    @Query("UPDATE books SET coverFile = :coverFile, serverCoverHash = :serverCoverHash WHERE id = :bookId AND serverHash IS NULL")
    suspend fun updateCover(bookId: Long, coverFile: String?, serverCoverHash: String?): Int

    @Query("UPDATE books SET stateDirty = :dirty WHERE id = :bookId")
    suspend fun setStateDirty(bookId: Long, dirty: Boolean)

    @Query("UPDATE books SET serverStateAt = :at WHERE id = :bookId")
    suspend fun setServerStateAt(bookId: Long, at: Long?)

    @Query("UPDATE books SET folder = :folder WHERE id = :bookId")
    suspend fun setFolder(bookId: Long, folder: String?)

    /** Swaps in re-imported content while keeping the book's id, reading state and sessions, and returns the old row. */
    @Transaction
    suspend fun replaceBook(bookId: Long, fresh: Book, chapters: List<Chapter>, toc: List<TocEntry>): Book? {
        val old = book(bookId) ?: return null
        update(old.updatedFrom(fresh, bookBytes(bookId), chapters.sumOf { it.byteSize }))
        deleteToc(bookId)
        deleteChapters(bookId)
        insert(chapters.map { it.copy(bookId = bookId) }, toc.map { it.copy(bookId = bookId) })
        return old
    }

    // Matching the href keeps counts from a replaced copy off the updated book's chapters.
    @Query("UPDATE chapters SET wordCount = :words WHERE bookId = :bookId AND chapterIndex = :chapterIndex AND href = :href")
    suspend fun setWordCount(bookId: Long, chapterIndex: Int, href: String, words: Int)

    @Transaction
    suspend fun setWordCounts(chapters: List<Chapter>) {
        chapters.forEach { setWordCount(it.bookId, it.chapterIndex, it.href, it.wordCount ?: 0) }
    }

    @Query("UPDATE books SET totalWords = (SELECT SUM(wordCount) FROM chapters WHERE bookId = :bookId) WHERE id = :bookId")
    suspend fun finishIndexing(bookId: Long)

    @Query(
        "UPDATE books SET chapterIndex = :chapterIndex, blockIndex = :blockIndex, scrollOffset = :scrollOffset, " +
            "progress = :progress, lastReadAt = :now, stateDirty = 1 WHERE id = :bookId",
    )
    suspend fun savePosition(bookId: Long, chapterIndex: Int, blockIndex: Int, scrollOffset: Int, progress: Float, now: Long)

    /**
     * Like [savePosition] for a position from another device, which the server already has. A position saved here
     * meanwhile is newer and stays.
     */
    @Query(
        "UPDATE books SET chapterIndex = :chapterIndex, blockIndex = :blockIndex, scrollOffset = :scrollOffset, " +
            "progress = :progress, lastReadAt = :now WHERE id = :bookId AND (lastReadAt IS NULL OR lastReadAt < :now)",
    )
    suspend fun adoptPosition(bookId: Long, chapterIndex: Int, blockIndex: Int, scrollOffset: Int, progress: Float, now: Long)

    @Query("UPDATE books SET title = :title WHERE id = :bookId")
    suspend fun rename(bookId: Long, title: String)

    @Query("DELETE FROM books WHERE id = :bookId")
    suspend fun deleteBook(bookId: Long)

    @Query("DELETE FROM chapters WHERE bookId = :bookId")
    suspend fun deleteChapters(bookId: Long)

    @Query("DELETE FROM toc WHERE bookId = :bookId")
    suspend fun deleteToc(bookId: Long)

    /** Saves [placeholder] without chapters or contents, for a server book whose EPUB was removed. */
    @Transaction
    suspend fun clearContent(placeholder: Book) {
        deleteToc(placeholder.id)
        deleteChapters(placeholder.id)
        update(placeholder)
    }

    @Transaction
    suspend fun delete(bookId: Long) {
        deleteToc(bookId)
        deleteChapters(bookId)
        deleteBook(bookId)
    }

    @Upsert
    suspend fun upsert(session: ReadingSession): Long

    /** Saves this device's reading day and marks the book for sending. */
    @Transaction
    suspend fun saveDay(session: ReadingSession): Long {
        val id = upsert(session)
        setStateDirty(session.bookId, true)
        return id
    }

    @Upsert
    suspend fun upsert(sessions: List<ReadingSession>)

    @Delete
    suspend fun delete(sessions: List<ReadingSession>)

    @Transaction
    suspend fun apply(merge: DayMerge) {
        upsert(merge.upserts)
        delete(merge.deletes)
    }

    @Query("SELECT * FROM reading_sessions WHERE bookId = :bookId")
    suspend fun allSessions(bookId: Long): List<ReadingSession>

    // A null bookId covers every book.
    @Query(
        "SELECT wordsRead AS words, readingMs AS ms FROM reading_sessions WHERE (:bookId IS NULL OR bookId = :bookId) AND id != :exclude " +
            "ORDER BY endedAt DESC LIMIT :limit",
    )
    suspend fun speed(bookId: Long?, exclude: Long, limit: Int): List<SpeedSample>

    @Query("SELECT * FROM reading_sessions WHERE bookId = :bookId ORDER BY startedAt DESC LIMIT :limit")
    fun sessions(bookId: Long, limit: Int): Flow<List<ReadingSession>>

    @Query(
        "SELECT COALESCE(SUM(activeMs), 0) AS activeMs, COALESCE(SUM(readingMs), 0) AS readingMs, COALESCE(SUM(wordsRead), 0) AS wordsRead, " +
            "COUNT(DISTINCT bookId) AS books FROM reading_sessions WHERE :bookId IS NULL OR bookId = :bookId",
    )
    fun totals(bookId: Long?): Flow<ReadingTotals>
}

@Database(entities = [Book::class, Chapter::class, TocEntry::class, ReadingSession::class], version = 6, exportSchema = false)
abstract class QuireDatabase : RoomDatabase() {
    abstract fun dao(): BookDao
}

val MIGRATION_1_2 = Migration(1, 2) { db ->
    db.execSQL(
        "CREATE TABLE IF NOT EXISTS `reading_sessions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
            "`bookId` INTEGER NOT NULL, `startedAt` INTEGER NOT NULL, `endedAt` INTEGER NOT NULL, `activeMs` INTEGER NOT NULL, " +
            "`readingMs` INTEGER NOT NULL, `wordsRead` INTEGER NOT NULL, `startChapter` INTEGER NOT NULL, " +
            "`endChapter` INTEGER NOT NULL, FOREIGN KEY(`bookId`) REFERENCES `books`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
    )
    db.execSQL("CREATE INDEX IF NOT EXISTS `index_reading_sessions_bookId` ON `reading_sessions` (`bookId`)")
}

val MIGRATION_2_3 = Migration(2, 3) { db ->
    db.execSQL("ALTER TABLE `books` ADD COLUMN `sourceUri` TEXT")
    db.execSQL("ALTER TABLE `books` ADD COLUMN `sourceModifiedAt` INTEGER NOT NULL DEFAULT 0")
    db.execSQL("ALTER TABLE `books` ADD COLUMN `sourceSize` INTEGER NOT NULL DEFAULT 0")
    db.execSQL("CREATE INDEX IF NOT EXISTS `index_books_sourceUri` ON `books` (`sourceUri`)")
}

val MIGRATION_3_4 = Migration(3, 4) { db ->
    db.execSQL("ALTER TABLE `books` ADD COLUMN `serverId` TEXT")
    db.execSQL("ALTER TABLE `books` ADD COLUMN `serverHash` TEXT")
    db.execSQL("ALTER TABLE `books` ADD COLUMN `serverCoverHash` TEXT")
}

// Existing server books are sent once, since older versions kept no record of what the server has.
val MIGRATION_4_5 = Migration(4, 5) { db ->
    db.execSQL("ALTER TABLE `books` ADD COLUMN `stateDirty` INTEGER NOT NULL DEFAULT 0")
    db.execSQL("ALTER TABLE `books` ADD COLUMN `serverStateAt` INTEGER")
    db.execSQL("UPDATE `books` SET `stateDirty` = 1 WHERE `serverId` IS NOT NULL")
}

val MIGRATION_5_6 = Migration(5, 6) { db ->
    db.execSQL("ALTER TABLE `books` ADD COLUMN `folder` TEXT")
}
