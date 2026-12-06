package com.maxrave.kotlinytmusicscraper.extractor

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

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
}
