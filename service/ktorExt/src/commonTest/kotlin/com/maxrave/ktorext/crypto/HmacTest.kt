package com.maxrave.ktorext.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Clock

/**
 * Runs on every target, so the JVM's `javax.crypto.Mac` and iOS's CommonCrypto are held to the same
 * expected strings. Reference values are RFC 4231 test case 2 (key "Jefe"), computed with Python's hmac.
 */
class HmacTest {
    private val data = "what do ya want for nothing?"

    @Test
    fun sha256MatchesTheRfcVector() {
        assertEquals("W9zBRr9gdU5qBCQmCJV1x1oAPwidJzmDnexYuWTsOEM=", Hmac("HmacSHA256", "Jefe").generateHmac(data))
    }

    @Test
    fun sha1AndSha512MatchTheRfcVector() {
        assertEquals("7/zfauXrL6LSdBbV8YTfnCWafHk=", Hmac("HmacSHA1", "Jefe").generateHmac(data))
        assertEquals(
            "Fkt6e/z4GeLjlfvnO1bgo4e9ZCIugx/WECcM1+olBVSXWL91wFqZSm0DT2X48Ob9yuqxo01Ka0tjbgcKOLznNw==",
            Hmac("HmacSHA512", "Jefe").generateHmac(data),
        )
    }

    @Test
    fun emptyAndNonAsciiInputMatch() {
        val hmac = Hmac("HmacSHA256", "simpmusic-lyrics")
        assertEquals("nHKXrA+CVpqUAu+N4Deq6Z7By0/Q1WyZEOlxf2NlWnw=", hmac.generateHmac(""))
        assertEquals("9bPSMgriakPcwleAeGYuj/1gq8ydtfAyNRA9qtXriVk=", hmac.generateHmac("1700000000000/v1/Sơn Tùng M-TP"))
    }

    @Test
    fun timestampPairSignsTimestampThenUri() {
        val hmac = Hmac("HmacSHA256", "simpmusic-lyrics")
        val (mac, timestamp) = hmac.getMacTimestampPair("/v1/abc")
        assertTrue(hmac.validateHmac("$timestamp/v1/abc", mac))
        assertFalse(hmac.validateHmac("$timestamp/v1/abd", mac))
        assertTrue(hmac.isValidTimestamp(timestamp))
    }

    @Test
    fun oldOrMalformedTimestampsAreRejected() {
        val hmac = Hmac("HmacSHA256", "simpmusic-lyrics")
        val sixMinutesAgo = Clock.System.now().toEpochMilliseconds() - 6 * 60 * 1000
        assertFalse(hmac.isValidTimestamp(sixMinutesAgo.toString()))
        assertFalse(hmac.isValidTimestamp("not a number"))
    }
}
