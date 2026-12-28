package com.watchreader.engine.local

import java.io.File

data class ParsedChapterMeta(
    val chapterIndex: Int,
    val title: String,
    val startOffset: Long = 0L,
    val endOffset: Long = 0L,
    val href: String = ""
)

data class ParsedBookMeta(
    val title: String,
    val author: String,
    val charset: String,
    val chapters: List<ParsedChapterMeta>
)

interface LocalBookParser {
    fun canHandle(file: File): Boolean
    fun parseMetadata(file: File): ParsedBookMeta
    fun readChapterContent(
        file: File,
        chapterIndex: Int,
        startOffset: Long,
        endOffset: Long,
        href: String,
        charsetName: String
    ): String
}
