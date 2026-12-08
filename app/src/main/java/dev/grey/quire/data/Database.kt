package dev.grey.quire.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Database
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
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

/** [sourceUri] is the watched-folder document this book was imported from, or null for single imports. */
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
)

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

data class ChapterStat(val title: String?, val byteSize: Long, val wordCount: Int?)

data class ChapterRef(val href: String, val title: String?)

data class PendingChapter(val chapterIndex: Int, val href: String)

@Dao
interface BookDao {
    @Query("SELECT * FROM books ORDER BY COALESCE(lastReadAt, addedAt) DESC")
    fun books(): Flow<List<Book>>

    @Query("SELECT * FROM books WHERE id = :id")
    suspend fun book(id: Long): Book?

    @Query("SELECT title, byteSize, wordCount FROM chapters WHERE bookId = :bookId ORDER BY chapterIndex")
    fun chapterStats(bookId: Long): Flow<List<ChapterStat>>

    @Query("SELECT href, title FROM chapters WHERE bookId = :bookId ORDER BY chapterIndex")
    suspend fun chapterRefs(bookId: Long): List<ChapterRef>

    @Query("SELECT * FROM toc WHERE bookId = :bookId ORDER BY position")
    suspend fun toc(bookId: Long): List<TocEntry>

    @Query("SELECT chapterIndex, href FROM chapters WHERE bookId = :bookId AND wordCount IS NULL ORDER BY chapterIndex")
    suspend fun unindexedChapters(bookId: Long): List<PendingChapter>

    @Query("SELECT * FROM books WHERE sourceUri IS NOT NULL")
    suspend fun sourcedBooks(): List<Book>

    @Query("SELECT COALESCE(SUM(byteSize), 0) FROM chapters WHERE bookId = :bookId")
    suspend fun bookBytes(bookId: Long): Long

    @Query("SELECT id FROM books WHERE totalWords IS NULL")
    suspend fun unindexedBooks(): List<Long>

    @Insert
    suspend fun insert(book: Book): Long

    @Insert
    suspend fun insertChapters(chapters: List<Chapter>)

    @Insert
    suspend fun insertToc(entries: List<TocEntry>)

    @Transaction
    suspend fun insertBook(book: Book, chapters: List<Chapter>, toc: List<TocEntry>): Long {
        val id = insert(book)
        insertChapters(chapters.map { it.copy(bookId = id) })
        insertToc(toc.map { it.copy(bookId = id) })
        return id
    }

    @Update
    suspend fun update(book: Book)

    /** Swaps in re-imported content while keeping the book's id, reading state and sessions, and returns the old row. */
    @Transaction
    suspend fun replaceBook(bookId: Long, fresh: Book, chapters: List<Chapter>, toc: List<TocEntry>): Book? {
        val old = book(bookId) ?: return null
        update(old.updatedFrom(fresh, bookBytes(bookId), chapters.sumOf { it.byteSize }))
        deleteToc(bookId)
        deleteChapters(bookId)
        insertChapters(chapters.map { it.copy(bookId = bookId) })
        insertToc(toc.map { it.copy(bookId = bookId) })
        return old
    }

    // Matching the href keeps counts from a replaced copy off the updated book's chapters.
    @Query("UPDATE chapters SET wordCount = :words WHERE bookId = :bookId AND chapterIndex = :chapterIndex AND href = :href")
    suspend fun setWordCount(bookId: Long, chapterIndex: Int, href: String, words: Int)

    @Transaction
    suspend fun setWordCounts(bookId: Long, counts: List<Pair<PendingChapter, Int>>) {
        counts.forEach { (chapter, words) -> setWordCount(bookId, chapter.chapterIndex, chapter.href, words) }
    }

    @Query("UPDATE books SET totalWords = (SELECT SUM(wordCount) FROM chapters WHERE bookId = :bookId) WHERE id = :bookId")
    suspend fun finishIndexing(bookId: Long)

    @Query(
        "UPDATE books SET chapterIndex = :chapterIndex, blockIndex = :blockIndex, scrollOffset = :scrollOffset, " +
            "progress = :progress, lastReadAt = :now WHERE id = :bookId",
    )
    suspend fun savePosition(bookId: Long, chapterIndex: Int, blockIndex: Int, scrollOffset: Int, progress: Float, now: Long)

    @Query("UPDATE books SET title = :title WHERE id = :bookId")
    suspend fun rename(bookId: Long, title: String)

    @Query("DELETE FROM books WHERE id = :bookId")
    suspend fun deleteBook(bookId: Long)

    @Query("DELETE FROM chapters WHERE bookId = :bookId")
    suspend fun deleteChapters(bookId: Long)

    @Query("DELETE FROM toc WHERE bookId = :bookId")
    suspend fun deleteToc(bookId: Long)

    @Transaction
    suspend fun delete(bookId: Long) {
        deleteToc(bookId)
        deleteChapters(bookId)
        deleteBook(bookId)
    }
}

/**
 * One stretch of reading. [activeMs] excludes idle pauses, and [wordsRead] with [readingMs]
 * covers only natural forward reading at a plausible speed, which is what speed estimates use.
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
interface SessionDao {
    @Upsert
    suspend fun upsert(session: ReadingSession): Long

    @Query(
        "SELECT wordsRead AS words, readingMs AS ms FROM reading_sessions WHERE bookId = :bookId AND id != :exclude " +
            "ORDER BY endedAt DESC LIMIT :limit",
    )
    suspend fun bookSpeed(bookId: Long, exclude: Long, limit: Int): List<SpeedSample>

    @Query("SELECT wordsRead AS words, readingMs AS ms FROM reading_sessions WHERE id != :exclude ORDER BY endedAt DESC LIMIT :limit")
    suspend fun speed(exclude: Long, limit: Int): List<SpeedSample>

    @Query("SELECT * FROM reading_sessions WHERE bookId = :bookId ORDER BY startedAt DESC LIMIT :limit")
    fun sessions(bookId: Long, limit: Int): Flow<List<ReadingSession>>

    @Query(
        "SELECT COALESCE(SUM(activeMs), 0) AS activeMs, COALESCE(SUM(readingMs), 0) AS readingMs, " +
            "COALESCE(SUM(wordsRead), 0) AS wordsRead, COUNT(DISTINCT bookId) AS books FROM reading_sessions WHERE bookId = :bookId",
    )
    fun bookTotals(bookId: Long): Flow<ReadingTotals>

    @Query(
        "SELECT COALESCE(SUM(activeMs), 0) AS activeMs, COALESCE(SUM(readingMs), 0) AS readingMs, " +
            "COALESCE(SUM(wordsRead), 0) AS wordsRead, COUNT(DISTINCT bookId) AS books FROM reading_sessions",
    )
    fun totals(): Flow<ReadingTotals>
}

@Database(entities = [Book::class, Chapter::class, TocEntry::class, ReadingSession::class], version = 3)
abstract class QuireDatabase : RoomDatabase() {
    abstract fun books(): BookDao

    abstract fun sessions(): SessionDao
}

val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `reading_sessions` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                "`bookId` INTEGER NOT NULL, `startedAt` INTEGER NOT NULL, `endedAt` INTEGER NOT NULL, `activeMs` INTEGER NOT NULL, " +
                "`readingMs` INTEGER NOT NULL, `wordsRead` INTEGER NOT NULL, `startChapter` INTEGER NOT NULL, " +
                "`endChapter` INTEGER NOT NULL, FOREIGN KEY(`bookId`) REFERENCES `books`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_reading_sessions_bookId` ON `reading_sessions` (`bookId`)")
    }
}

val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `books` ADD COLUMN `sourceUri` TEXT")
        db.execSQL("ALTER TABLE `books` ADD COLUMN `sourceModifiedAt` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `books` ADD COLUMN `sourceSize` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_books_sourceUri` ON `books` (`sourceUri`)")
    }
}
