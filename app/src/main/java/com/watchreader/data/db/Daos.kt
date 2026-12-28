package com.watchreader.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface BookDao {
    @Query("SELECT * FROM books ORDER BY CASE WHEN lastReadAt > 0 THEN lastReadAt ELSE addedAt END DESC")
    fun observeAllBooks(): Flow<List<BookEntity>>

    @Query("SELECT * FROM books ORDER BY CASE WHEN lastReadAt > 0 THEN lastReadAt ELSE addedAt END DESC")
    suspend fun getAllBooksSnapshot(): List<BookEntity>

    @Query("SELECT * FROM books WHERE id = :bookId LIMIT 1")
    suspend fun getBookById(bookId: Long): BookEntity?

    @Query("SELECT * FROM books WHERE filePath = :filePath LIMIT 1")
    suspend fun getBookByFilePath(filePath: String): BookEntity?

    @Query("SELECT * FROM books WHERE origin = 'ONLINE' AND bookUrl = :bookUrl LIMIT 1")
    suspend fun getOnlineBookByUrl(bookUrl: String): BookEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertBook(book: BookEntity): Long

    @Query(
        "UPDATE books SET currentChapterIndex = :chapterIndex, " +
            "currentCharOffset = :charOffset, lastReadAt = :lastReadAt WHERE id = :bookId"
    )
    suspend fun updateReadingProgress(
        bookId: Long,
        chapterIndex: Int,
        charOffset: Int,
        lastReadAt: Long = System.currentTimeMillis()
    )

    @Query(
        "UPDATE books SET sourceId = :sourceId, bookUrl = :bookUrl, tocUrl = :tocUrl, " +
            "totalChapters = :totalChapters, lastChapterTitle = :lastChapterTitle WHERE id = :bookId"
    )
    suspend fun updateOnlineBookSource(
        bookId: Long,
        sourceId: Long,
        bookUrl: String,
        tocUrl: String,
        totalChapters: Int,
        lastChapterTitle: String
    )

    @Query("UPDATE books SET totalChapters = :totalChapters WHERE id = :bookId")
    suspend fun updateTotalChapters(bookId: Long, totalChapters: Int)

    @Query("DELETE FROM books WHERE id = :bookId")
    suspend fun deleteBookById(bookId: Long)
}

@Dao
interface ChapterDao {
    @Query("SELECT * FROM chapters WHERE bookId = :bookId ORDER BY chapterIndex ASC")
    suspend fun getChaptersForBook(bookId: Long): List<ChapterEntity>

    @Query("SELECT * FROM chapters WHERE bookId = :bookId AND chapterIndex = :chapterIndex LIMIT 1")
    suspend fun getChapter(bookId: Long, chapterIndex: Int): ChapterEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChapters(chapters: List<ChapterEntity>)

    @Query("DELETE FROM chapters WHERE bookId = :bookId")
    suspend fun deleteChaptersForBook(bookId: Long)

    @Transaction
    suspend fun replaceChaptersForBook(bookId: Long, chapters: List<ChapterEntity>) {
        deleteChaptersForBook(bookId)
        if (chapters.isNotEmpty()) {
            insertChapters(chapters)
        }
    }
}

@Dao
interface BookSourceDao {
    @Query("SELECT * FROM book_sources ORDER BY enabled DESC, addedAt DESC")
    fun observeAllSources(): Flow<List<BookSourceEntity>>

    @Query("SELECT COUNT(*) FROM book_sources WHERE enabled = 1")
    fun observeEnabledSourceCount(): Flow<Int>

    @Query("SELECT id, name, type, baseUrl, enabled, hasUnsupportedJs, addedAt FROM book_sources ORDER BY enabled DESC, addedAt DESC")
    fun observeSourceSummaries(): Flow<List<BookSourceSummary>>

    @Query("SELECT id, name, type, baseUrl, enabled, hasUnsupportedJs, addedAt FROM book_sources ORDER BY enabled DESC, addedAt DESC")
    suspend fun getSourceSummariesSnapshot(): List<BookSourceSummary>

    @Query("SELECT id, name, type, baseUrl, enabled, hasUnsupportedJs, addedAt FROM book_sources WHERE enabled = 1 ORDER BY addedAt DESC")
    suspend fun getEnabledSourceSummaries(): List<BookSourceSummary>

    @Query("SELECT * FROM book_sources ORDER BY enabled DESC, addedAt DESC")
    suspend fun getAllSourcesSnapshot(): List<BookSourceEntity>

    @Query("SELECT * FROM book_sources WHERE enabled = 1 ORDER BY addedAt DESC")
    suspend fun getEnabledSources(): List<BookSourceEntity>

    @Query("SELECT * FROM book_sources WHERE id IN (:sourceIds)")
    suspend fun getSourcesByIds(sourceIds: List<Long>): List<BookSourceEntity>

    @Query("SELECT * FROM book_sources WHERE id = :sourceId LIMIT 1")
    suspend fun getSourceById(sourceId: Long): BookSourceEntity?

    @Query("SELECT * FROM book_sources WHERE baseUrl = :baseUrl AND type = :type LIMIT 1")
    suspend fun findByBaseUrlAndType(baseUrl: String, type: String): BookSourceEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSource(source: BookSourceEntity): Long

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertSources(sources: List<BookSourceEntity>)

    @Query("UPDATE book_sources SET enabled = :enabled WHERE id = :sourceId")
    suspend fun setSourceEnabled(sourceId: Long, enabled: Boolean)

    @Query("UPDATE book_sources SET enabled = :enabled")
    suspend fun setAllEnabled(enabled: Boolean)

    @Query("DELETE FROM book_sources WHERE id = :sourceId")
    suspend fun deleteSourceById(sourceId: Long)

    @Query("DELETE FROM book_sources WHERE id IN (:sourceIds)")
    suspend fun deleteSourcesByIds(sourceIds: List<Long>)
}

@Dao
interface SearchHistoryDao {
    @Query("SELECT * FROM search_history ORDER BY searchedAt DESC LIMIT 12")
    fun observeHistory(): Flow<List<SearchHistoryEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: SearchHistoryEntity)

    @Query("DELETE FROM search_history")
    suspend fun clearAll()
}

@Dao
interface BrowserHistoryDao {
    @Query("SELECT * FROM browser_history ORDER BY visitedAt DESC LIMIT 50")
    fun observeHistory(): Flow<List<BrowserHistoryEntity>>

    @Query("SELECT * FROM browser_history ORDER BY visitedAt DESC LIMIT 50")
    suspend fun getHistorySnapshot(): List<BrowserHistoryEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entry: BrowserHistoryEntity)

    @Query("DELETE FROM browser_history WHERE url = :url")
    suspend fun deleteByUrl(url: String)

    @Query("DELETE FROM browser_history")
    suspend fun clearAll()
}
