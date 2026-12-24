package com.maxrave.kotlinytmusicscraper.extractor

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StreamUrlsTest {
    private fun array(text: String) = Json.parseToJsonElement(text) as JsonArray

    @Test
    fun selectsOnlyAacItagsInOrder() {
        val formats =
            array(
                """[
                {"itag":251,"url":"https://a/251"},
                {"itag":141,"url":"https://a/141"},
                {"itag":137,"url":"https://a/137"},
                {"itag":140,"signatureCipher":"s=abc&sp=sig&url=https%3A%2F%2Fa%2F140"},
                {"itag":139}
                ]""",
            )
        val selected = selectAacFormats(formats)
        assertEquals(listOf(140, 141), selected.map { it.itag })
        assertNull(selected[0].url)
        assertNotNull(selected[0].signatureCipher)
        assertEquals("https://a/141", selected[1].url)
        assertEquals(emptyList(), selectAacFormats(null))
    }

    @Test
    fun parsesSignatureCipher() {
        val parts =
            parseSignatureCipher("s=AB%3DC%2Bd&sp=sig&url=https%3A%2F%2Frr1.googlevideo.com%2Fvideoplayback%3Fid%3D1%26n%3Dxyz%26itag%3D140")
        assertNotNull(parts)
        assertEquals("AB=C+d", parts.signature)
        assertEquals("sig", parts.signatureParam)
        assertEquals("https://rr1.googlevideo.com/videoplayback?id=1&n=xyz&itag=140", parts.url)
    }

    @Test
    fun signatureParamDefaultsAndMissingUrl() {
        assertEquals("signature", parseSignatureCipher("s=x&url=https%3A%2F%2Fa%2Fb")?.signatureParam)
        assertNull(parseSignatureCipher("s=x&sp=sig"))
    }

    @Test
    fun readsNParameter() {
        assertEquals("abc_-9", nParameterOf("https://h/videoplayback?a=1&n=abc_-9&b=2"))
        assertNull(nParameterOf("https://h/videoplayback?a=1&nn=2"))
        assertNull(nParameterOf("https://h/videoplayback"))
    }

    @Test
    fun replacesNAndKeepsEverythingElseVerbatim() {
        val url = "https://h/videoplayback?expire=1&n=old&sig=a%3Db&clen=123&lsig=AAA%3D"
        assertEquals(
            "https://h/videoplayback?expire=1&n=new_N&sig=a%3Db&clen=123&lsig=AAA%3D",
            rebuildUrl(url, newN = "new_N"),
        )
    }

    @Test
    fun appendsEncodedSignature() {
        val rebuilt = rebuildUrl("https://h/v?a=1&n=old", newN = "new", signature = "X=Y+Z", signatureParam = "sig")
        assertEquals("https://h/v?a=1&n=new&sig=X%3DY%2BZ", rebuilt)
    }

    @Test
    fun leavesUrlAloneWhenNothingToDo() {
        val url = "https://h/v?a=1&b=2"
        assertEquals(url, rebuildUrl(url))
        assertEquals(24_140_597L, contentLengthOfUrl("https://h/v?clen=24140597&x=1"))
        assertNull(contentLengthOfUrl("https://h/v?x=1"))
    }

    @Test
    fun readsTheStreamLengthFromTheUrl() {
        assertEquals(257_342L, durationMsOfUrl("https://h/v?itag=140&dur=257.342&clen=4168063"))
        assertEquals(60_000L, durationMsOfUrl("https://h/v?dur=60"))
        assertNull(durationMsOfUrl("https://h/v?x=1"))
        assertNull(durationMsOfUrl("https://h/v?dur=0.000"))
        assertNull(durationMsOfUrl("https://h/v?dur=abc"))
    }

    @Test
    fun resolvedClientGoesFirstAndCutOffGoesLast() {
        val order = listOf("VISIONOS", "WEB_REMIX", "ANDROID", "VR")
        assertEquals(listOf("ANDROID", "VISIONOS", "WEB_REMIX", "VR"), reorderClients(order, "ANDROID", ClientEvent.RESOLVED))
        assertEquals(listOf("WEB_REMIX", "ANDROID", "VR", "VISIONOS"), reorderClients(order, "VISIONOS", ClientEvent.CUT_OFF))
        // Already in place: nothing moves.
        assertEquals(order, reorderClients(order, "VISIONOS", ClientEvent.RESOLVED))
        assertEquals(order, reorderClients(order, "VR", ClientEvent.CUT_OFF))
        // Unknown client leaves the order alone.
        assertEquals(order, reorderClients(order, "TV", ClientEvent.RESOLVED))
    }

    @Test
    fun eventsAccumulateAcrossTheSession() {
        var order = listOf("A", "B", "C")
        order = reorderClients(order, "A", ClientEvent.CUT_OFF) // B C A
        order = reorderClients(order, "C", ClientEvent.RESOLVED) // C B A
        order = reorderClients(order, "B", ClientEvent.CUT_OFF) // C A B
        assertEquals(listOf("C", "A", "B"), order)
    }

    @Test
    fun sameFileNeedsItagClenAndLmtEqual() {
        val a = "https://rr1---sn-aaa.googlevideo.com/videoplayback?itag=140&clen=100&lmt=55&expire=1&sig=x"
        val b = "https://rr2---sn-bbb.googlevideo.com/videoplayback?sig=y&lmt=55&clen=100&itag=140"
        assertTrue(sameFile(a, b))
        assertFalse(sameFile(a, b.replace("clen=100", "clen=101")))
        assertFalse(sameFile(a, b.replace("lmt=55", "lmt=56")))
        assertFalse(sameFile(a, b.replace("itag=140", "itag=141")))
        assertFalse(sameFile(a, b.replace("&lmt=55", "")))
        val noItag = "https://h/v?clen=1&lmt=2"
        assertFalse(sameFile(noItag, noItag))
    }

    @Test
    fun secondHostUsesSecondMnAndFvip() {
        val url = "https://rr1---sn-8qj-nbo6d.googlevideo.com/videoplayback?id=1&mn=sn-8qj-nbo6d,sn-8qj-nboz&fvip=4&itag=140"
        assertEquals(
            "https://rr4---sn-8qj-nboz.googlevideo.com/videoplayback?id=1&mn=sn-8qj-nbo6d,sn-8qj-nboz&fvip=4&itag=140",
            secondHost(url),
        )
    }

    @Test
    fun secondHostRefusesAnythingOdd() {
        val ok = "https://rr1---sn-a.googlevideo.com/videoplayback?mn=sn-a,sn-b&fvip=3"
        assertNotNull(secondHost(ok))
        assertNull(secondHost("https://rr1---sn-a.googlevideo.com/v?mn=sn-a&fvip=3")) // one server only
        assertNull(secondHost("https://rr1---sn-a.googlevideo.com/v?mn=sn-a,sn-b")) // no fvip
        assertNull(secondHost("https://rr1---sn-a.googlevideo.com/v?mn=sn-a,xx-b&fvip=3")) // not sn-
        assertNull(secondHost("https://rr1---sn-a.googlevideo.com/v?mn=sn-a,sn-b.evil.com&fvip=3"))
        assertNull(secondHost("https://rr1---sn-a.googlevideo.com/v?mn=sn-a,sn-b&fvip=3a"))
        assertNull(secondHost("http://rr1---sn-a.googlevideo.com/v?mn=sn-a,sn-b&fvip=3")) // not https
        assertNull(secondHost("https://evil.com/v?mn=sn-a,sn-b&fvip=3"))
        assertNull(secondHost("https://googlevideo.com.evil.com/v?mn=sn-a,sn-b&fvip=3"))
        assertNull(secondHost("https://rr3---sn-b.googlevideo.com/v?mn=sn-a,sn-b&fvip=3")) // already there
    }
}
