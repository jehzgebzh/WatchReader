package com.watchreader.data.db

import androidx.compose.runtime.Immutable
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

enum class BookFormat {
    TXT,
    EPUB,
    ONLINE
}

enum class BookOrigin {
    LOCAL,
    ONLINE
}

@Immutable
@Entity(tableName = "books")
data class BookEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val title: String,
    val author: String = "未知作者",
    val format: String = BookFormat.TXT.name,
    val origin: String = BookOrigin.LOCAL.name,
    val filePath: String,
    val charset: String = "UTF-8",
    val totalChapters: Int = 0,
    val currentChapterIndex: Int = 0,
    val currentCharOffset: Int = 0,
    val fileSizeBytes: Long = 0L,
    val addedAt: Long = System.currentTimeMillis(),
    val lastReadAt: Long = 0L,
    // Phase 3 online book fields
    val sourceId: Long = 0L,
    val bookUrl: String = "",
    val tocUrl: String = "",
    val intro: String = "",
    val lastChapterTitle: String = ""
) {
    val isOnlineBook: Boolean
        get() = origin == BookOrigin.ONLINE.name

    val progressPercent: Int
        get() = if (totalChapters <= 0) {
            0
        } else {
            (((currentChapterIndex + 1).toFloat() / totalChapters.toFloat()) * 100f)
                .toInt()
                .coerceIn(0, 100)
        }
}

@Immutable
@Entity(
    tableName = "chapters",
    foreignKeys = [
        ForeignKey(
            entity = BookEntity::class,
            parentColumns = ["id"],
            childColumns = ["bookId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [
        Index(value = ["bookId", "chapterIndex"], unique = true)
    ]
)
data class ChapterEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val bookId: Long,
    val chapterIndex: Int,
    val title: String,
    val startOffset: Long = 0L,
    val endOffset: Long = 0L,
    val href: String = ""
)

@Immutable
@Entity(
    tableName = "book_sources",
    indices = [Index(value = ["baseUrl"], unique = false)]
)
data class BookSourceEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0L,
    val name: String,
    /** LEGADO / OPDS / WEBDAV */
    val type: String,
    val baseUrl: String,
    val enabled: Boolean = true,
    val hasUnsupportedJs: Boolean = false,
    val configJson: String,
    val addedAt: Long = System.currentTimeMillis()
)

/**
 * Lightweight Room projection omitting [BookSourceEntity.configJson].
 * Prevents multi-megabyte SQLite CursorWindow allocations when hundreds of Legado sources are imported.
 */
@Immutable
data class BookSourceSummary(
    val id: Long,
    val name: String,
    val type: String,
    val baseUrl: String,
    val enabled: Boolean,
    val hasUnsupportedJs: Boolean,
    val addedAt: Long
)

@Immutable
@Entity(tableName = "search_history")
data class SearchHistoryEntity(
    @PrimaryKey
    val keyword: String,
    val mode: String = "ALL",
    val searchedAt: Long = System.currentTimeMillis()
)

@Immutable
@Entity(
    tableName = "browser_history",
    indices = [Index(value = ["visitedAt"], unique = false)]
)
data class BrowserHistoryEntity(
    @PrimaryKey
    val url: String,
    val title: String,
    val visitedAt: Long = System.currentTimeMillis()
)
