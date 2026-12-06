package com.maxrave.kotlinytmusicscraper.utils

import com.maxrave.kotlinytmusicscraper.cipher.QuickJsEngine
import com.maxrave.kotlinytmusicscraper.extension.sha256
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * The helpers that moved off `java.security`, `java.time` and `String.format` so the scraper compiles
 * for iOS. Reference digests computed with Python's hashlib.
 */
class PortableHelpersTest {
    @Test
    fun sha1IsLowercaseHex() {
        assertEquals("a9993e364706816aba3e25717850c26c9cd0d89d", sha1("abc"))
    }

    @Test
    fun sha256HashesUtf8() {
        assertEquals("992d4250cf20a56482fe06b97d6d547b606b237703aef699a1d18d530d791de4", "Sơn Tùng".sha256())
    }

    @Test
    fun toHexPadsEveryByte() {
        assertEquals("000fff7f80", byteArrayOf(0, 15, -1, 127, -128).toHex())
    }

    @Test
    fun netscapeCookiesExpireAboutAYearFromNow() {
        val line = generateNetscapeCookies(mapOf("SID" to "x")).lines().last()
        val expiry = line.split("\t")[4].toLong()
        val inAYear = Clock.System.now().epochSeconds + 86400 * 365
        assertTrue(expiry in (inAYear - 60)..(inAYear + 60), "expiry $expiry, expected about $inAYear")
    }

    /** QuickJS is the cipher engine's runtime: proves the native library loads and evaluates on this target. */
    @Test
    fun quickJsEvaluates() =
        runBlocking {
            val engine = QuickJsEngine(Dispatchers.Default)
            engine.initialize()
            assertEquals("6", engine.evaluate("[1, 2, 3].reduce((a, b) => a + b)", 64))
            assertEquals("ơn", engine.evaluate("'Sơn'.slice(1)", 64))
            // A control character goes through the hand-padded \uXXXX escape and must come back intact.
            val tricky = "a\u0001b\u001f\"q\"\\\n"
            assertEquals(tricky, engine.evaluate(QuickJsEngine.jsStringLiteral(tricky), 64))
            engine.dispose()
        }

    @Test
    fun controlCharactersEscapeToFourHexDigits() {
        assertEquals("\"a\\u0001\\u001fb\"", QuickJsEngine.jsStringLiteral("a\u0001\u001fb"))
    }
}
