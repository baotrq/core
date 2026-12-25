package com.simpmusic.media_jvm.mpv

import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.URI
import java.util.Collections

class RelayChunksTest {
    @Test
    fun rangesTheRelaySplits() {
        assertEquals(AskedRange(0, null), askedRange(null))
        assertEquals(AskedRange(500, null), askedRange("bytes=500-"))
        assertEquals(AskedRange(500, 999), askedRange("bytes=500-999"))
        assertNull(askedRange("bytes=-500"))
        assertNull(askedRange("bytes=0-1,5-9"))
        assertNull(askedRange("bytes=9-5"))
    }

    @Test
    fun chunksStartSmallGrowAndStopAtTheEnd() {
        assertEquals("bytes=100-262243", chunkRange(100, FIRST_CHUNK_BYTES, null))
        assertEquals("bytes=100-200", chunkRange(100, FIRST_CHUNK_BYTES, 200))
        assertEquals(512L * 1024, nextChunkSize(FIRST_CHUNK_BYTES))
        assertEquals(MAX_CHUNK_BYTES, nextChunkSize(MAX_CHUNK_BYTES))
    }

    @Test
    fun contentRangeNeedsItsSize() {
        assertEquals(10L to 100L, contentRange("bytes 10-19/100"))
        assertNull(contentRange("bytes 10-19/*"))
        assertNull(contentRange(null))
    }

    // A file a little over two chunks past the first, served only in the ranges asked for.
    private val file = ByteArray(3 * 1024 * 1024 + 123) { (it % 251).toByte() }

    private fun withServer(block: (url: String, asked: List<String>) -> Unit) {
        val asked = Collections.synchronizedList(mutableListOf<String>())
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/file") { exchange ->
            val range = exchange.requestHeaders.getFirst("Range")
            asked += range.orEmpty()
            val (first, last) = range.removePrefix("bytes=").split("-").map { it.toLong() }
            val end = minOf(last, file.size - 1L)
            exchange.responseHeaders.add("Content-Range", "bytes $first-$end/${file.size}")
            exchange.sendResponseHeaders(206, end - first + 1)
            exchange.responseBody.use { it.write(file, first.toInt(), (end - first + 1).toInt()) }
        }
        server.createContext("/gone") { exchange ->
            exchange.sendResponseHeaders(403, -1)
            exchange.close()
        }
        server.start()
        try {
            block("http://127.0.0.1:${server.address.port}", asked)
        } finally {
            server.stop(0)
        }
    }

    private fun open(
        url: String,
        range: String?,
    ): HttpURLConnection {
        val link = StreamRelay.chunkedLink(url)!!
        return (URI(link).toURL().openConnection() as HttpURLConnection).apply {
            range?.let { setRequestProperty("Range", it) }
        }
    }

    @Test
    fun anOpenEndedRequestIsFetchedInClosedRanges() =
        withServer { url, asked ->
            val connection = open("$url/file", "bytes=1000-")
            assertEquals(206, connection.responseCode)
            assertEquals("bytes 1000-${file.size - 1}/${file.size}", connection.getHeaderField("Content-Range"))
            assertArrayEquals(file.copyOfRange(1000, file.size), connection.inputStream.readBytes())
            assertEquals("bytes=1000-263143", asked.first())
            assertEquals(true, asked.size > 2 && asked.none { it.endsWith("-") })
        }

    @Test
    fun aClosedOrAbsentRangeKeepsItsShape() =
        withServer { url, _ ->
            val closed = open("$url/file", "bytes=10-19")
            assertEquals(206, closed.responseCode)
            assertArrayEquals(file.copyOfRange(10, 20), closed.inputStream.readBytes())
            val whole = open("$url/file", null)
            assertEquals(200, whole.responseCode)
            assertArrayEquals(file, whole.inputStream.readBytes())
        }

    @Test
    fun aRefusedLinkKeepsItsStatus() =
        withServer { url, _ ->
            assertEquals(403, open("$url/gone", "bytes=0-").responseCode)
        }
}
