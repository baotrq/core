package com.maxrave.kotlinytmusicscraper.extractor

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import com.maxrave.ktorext.getEngine
import kotlinx.cinterop.toKString
import kotlinx.coroutines.runBlocking
import platform.posix.getenv
import kotlin.test.Test
import okio.Path.Companion.toPath
import kotlin.test.assertTrue
import kotlin.time.TimeSource

/**
 * Opt-in: hits YouTube and googlevideo. Does nothing unless SIMPMUSIC_NET_TEST=1 is in the test
 * process environment. Run with:
 *   SIMCTL_CHILD_SIMPMUSIC_NET_TEST=1 ./gradlew --init-script <ios-13mini.init.gradle> :kotlinYtmusicScraper:iosSimulatorArm64Test --tests '*RealNetworkStreamTest*'
 * (simctl hands SIMCTL_CHILD_* to the simulator process with the prefix removed).
 */
@OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)
class RealNetworkStreamTest {
    @Test
    fun resolvesAndFetchesRealStreams() {
        if (getenv("SIMPMUSIC_NET_TEST")?.toKString() != "1") return
        // The extractor logs through Logger; Info and above land in this folder (the simulator shares the Mac's filesystem).
        com.maxrave.logger.Logger.enableFileLogging("/tmp/simpmusic-nettest-logs")
        val ids = listOf("fJ9rUzIMcZQ", "kJQP7kiw5Fk", "OPf0YbXqDm0", "dQw4w9WgXcQ", "9bZkp7q19f0", "JGwWNGJdvx8", "RgKAFK5djSk", "hT_nvWreIhg")
        val extractor = IosStreamExtractor()
        val http = HttpClient(getEngine())
        var resolved = 0
        runBlocking {
            for (id in ids) {
                val mark = TimeSource.Monotonic.markNow()
                val urls = extractor.resolve(id)
                println("NETTEST $id client=${extractor.lastClient} itags=${urls.map { it.first }} resolved in ${mark.elapsedNow()}")
                if (urls.isEmpty()) {
                    println("NETTEST $id NO PLAYABLE URL (every client gated or refused)")
                    continue
                }
                resolved++
                // Handed to the bare-AVPlayer check (a local file, deliberately not logged).
                if (resolved == 1) {
                    okio.FileSystem.SYSTEM.write("/tmp/simpmusic-nettest-url.txt".toPath()) { writeUtf8(urls.first().second) }
                }
                for ((itag, url) in urls) {
                    val clen = contentLengthOfUrl(url) ?: error("no clen")
                    for ((label, range) in listOf("start" to "bytes=0-1023", "middle" to "bytes=${clen / 2}-${clen / 2 + 1023}", "end" to "bytes=${clen - 1024}-${clen - 1}")) {
                        val r = http.get(url) { header(HttpHeaders.Range, range) }
                        println("NETTEST $id itag=$itag $label status=${r.status.value} type=${r.headers[HttpHeaders.ContentType]} len=${r.headers[HttpHeaders.ContentLength]}")
                        assertTrue(r.status.value == 200 || r.status.value == 206)
                        assertTrue(r.headers[HttpHeaders.ContentType]?.startsWith("audio/mp4") == true)
                    }
                }
            }
        }
        assertTrue(resolved > 0, "no id resolved at all")
    }
}
