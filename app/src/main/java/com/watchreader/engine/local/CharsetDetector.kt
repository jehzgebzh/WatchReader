package com.watchreader.engine.local

import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Lightweight charset detector tailored for Chinese/English TXT e-books on smartwatches.
 * Supports UTF-8 (with/without BOM), UTF-16LE/BE, and falls back to GB18030 (superset of GBK/GB2312).
 */
object CharsetDetector {

    private const val SAMPLE_SIZE = 16 * 1024

    fun detect(file: File): Charset {
        if (!file.exists() || file.length() == 0L) return StandardCharsets.UTF_8
        val sample = ByteArray(minOf(file.length(), SAMPLE_SIZE.toLong()).toInt())
        FileInputStream(file).use { input ->
            var offset = 0
            while (offset < sample.size) {
                val read = input.read(sample, offset, sample.size - offset)
                if (read <= 0) break
                offset += read
            }
            return detect(sample.copyOf(offset))
        }
    }

    fun detect(bytes: ByteArray): Charset {
        if (bytes.isEmpty()) return StandardCharsets.UTF_8

        // 1. Check BOM markers first
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return StandardCharsets.UTF_8
        }
        if (bytes.size >= 2) {
            if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
                return StandardCharsets.UTF_16LE
            }
            if (bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
                return StandardCharsets.UTF_16BE
            }
        }

        // 2. Check strict UTF-8 validity (trim up to 3 trailing bytes in case sample cut mid-character)
        val safeLen = trimTrailingUtf8Incomplete(bytes)
        if (safeLen > 0 && isValidUtf8(bytes, safeLen)) {
            return StandardCharsets.UTF_8
        }

        // 3. Fallback to GB18030 (covers GBK / GB2312 / Chinese legacy TXT files)
        return runCatching { Charset.forName("GB18030") }
            .getOrElse { Charset.forName("GBK") }
    }

    private fun trimTrailingUtf8Incomplete(bytes: ByteArray): Int {
        var end = bytes.size
        // Strip at most 3 trailing continuation/leading bytes if sample reached buffer cap
        if (end < SAMPLE_SIZE) return end
        var inspected = 0
        while (end > 0 && inspected < 4) {
            val b = bytes[end - 1].toInt() and 0xFF
            if (b < 0x80) break // ASCII boundary is safe
            end--
            inspected++
            if ((b and 0xC0) == 0xC0) {
                // Reached UTF-8 leading byte; cut right before it
                break
            }
        }
        return end
    }

    private fun isValidUtf8(bytes: ByteArray, length: Int): Boolean {
        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes, 0, length))
            true
        } catch (_: Exception) {
            false
        }
    }
}
