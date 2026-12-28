package com.watchreader.server

import com.watchreader.data.db.BookEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

class WifiAssistantServerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `detects same subnet vs different subnet accurately`() {
        assertTrue(LanAddressResolver.isSameSubnet("192.168.1.25", "192.168.1.108", 24))
        assertFalse(LanAddressResolver.isSameSubnet("192.168.1.25", "192.168.2.108", 24))
        assertTrue(LanAddressResolver.isSameSubnet("10.10.1.5", "10.10.99.8", 16))
        assertFalse(LanAddressResolver.isSameSubnet("10.10.1.5", "10.11.1.5", 16))
        assertTrue(LanAddressResolver.isSameSubnet("192.168.1.25", "::ffff:192.168.1.99", 24))
    }

    @Test
    fun `sanitizes path traversal and preserves Chinese filenames`() {
        val sanitized = WifiAssistantServer.sanitizeFilename("../../三体：黑暗森林+C++.epub")
        assertEquals("三体：黑暗森林+C++.epub", sanitized)
    }

    @Test
    fun `streams uploaded txt book and updates bookshelf over loopback HTTP`() {
        val booksDir = tempFolder.newFolder("books")
        val importedBooks = mutableListOf<BookEntity>()

        val delegate = object : WifiTransferDelegate {
            override val targetBooksDir: File = booksDir
            override fun loadWebAssetHtml(): String = "<html><body>WatchReader</body></html>"
            override fun getNetworkInfo(): LanNetworkInfo = LanNetworkInfo(
                kind = LanNetworkKind.WIFI_LAN,
                ipAddress = "192.168.1.20",
                prefixLength = 24,
                interfaceName = "wlan0"
            )
            override fun listBooksSync(): List<BookEntity> = importedBooks.toList()
            override fun importUploadedFileSync(file: File): BookEntity {
                val entity = BookEntity(
                    id = (importedBooks.size + 1).toLong(),
                    title = file.nameWithoutExtension,
                    format = "TXT",
                    filePath = file.absolutePath,
                    totalChapters = 2,
                    fileSizeBytes = file.length()
                )
                importedBooks.add(entity)
                return entity
            }

            override fun deleteBookSync(bookId: Long): Boolean {
                return importedBooks.removeAll { it.id == bookId }
            }
        }

        val server = WifiAssistantServer(0, delegate)
        server.start(5000, false)
        try {
            val port = server.listeningPort
            val bookName = "测试小说.txt"
            val payload = "第一章 初见\n你好，腕阅 Wi-Fi 传书测试！".toByteArray(StandardCharsets.UTF_8)

            val uploadUrl = URL("http://127.0.0.1:$port/api/upload?name=${URLEncoder.encode(bookName, "UTF-8")}")
            val conn = (uploadUrl.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                setFixedLengthStreamingMode(payload.size)
                setRequestProperty("Content-Type", "application/octet-stream")
            }
            conn.outputStream.use { it.write(payload) }

            assertEquals(200, conn.responseCode)
            val responseText = conn.inputStream.bufferedReader().use { it.readText() }
            assertTrue(responseText.contains(""""ok":true"""))
            assertTrue(responseText.contains("测试小说"))

            val savedFile = File(booksDir, bookName)
            assertTrue(savedFile.exists())
            assertEquals(payload.size.toLong(), savedFile.length())
            assertEquals(1, server.receivedBooks.value.size)

            // Verify GET /api/books lists the uploaded book
            val listText = URL("http://127.0.0.1:$port/api/books").readText(StandardCharsets.UTF_8)
            assertTrue(listText.contains("测试小说"))
        } finally {
            server.stop()
        }
    }
}
