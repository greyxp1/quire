package dev.grey.quire.data

import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomDatabase
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "books")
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

    @Query("UPDATE chapters SET wordCount = :words WHERE bookId = :bookId AND chapterIndex = :chapterIndex")
    suspend fun setWordCount(bookId: Long, chapterIndex: Int, words: Int)

    @Transaction
    suspend fun setWordCounts(bookId: Long, counts: List<Pair<Int, Int>>) {
        counts.forEach { (index, words) -> setWordCount(bookId, index, words) }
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

@Database(entities = [Book::class, Chapter::class, TocEntry::class], version = 1, exportSchema = false)
abstract class QuireDatabase : RoomDatabase() {
    abstract fun books(): BookDao
}
