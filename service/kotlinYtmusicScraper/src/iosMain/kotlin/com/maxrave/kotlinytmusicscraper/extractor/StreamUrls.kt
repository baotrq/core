package com.maxrave.kotlinytmusicscraper.extractor

import io.ktor.http.decodeURLQueryComponent
import io.ktor.http.encodeURLParameter
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.math.roundToLong

/** The AAC (MP4) audio itags AVPlayer can play; Opus/WebM cannot be played there. */
internal val AAC_ITAGS = listOf(140, 141)

/** One adaptive format as the player response lists it: a plain [url], or a [signatureCipher] to open. */
internal data class RawFormat(
    val itag: Int,
    val url: String?,
    val signatureCipher: String?,
)

/** What a `signatureCipher` carries: the URL, the scrambled signature `s` and the query name `sp` it goes under. */
internal data class CipherParts(
    val url: String,
    val signature: String?,
    val signatureParam: String,
)

/** The AAC formats (itag 140, 141) from `streamingData.adaptiveFormats`, in that order, with nothing else. */
internal fun selectAacFormats(adaptiveFormats: JsonArray?): List<RawFormat> {
    val byItag =
        adaptiveFormats
            .orEmpty()
            .mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val itag = obj["itag"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                if (itag !in AAC_ITAGS) return@mapNotNull null
                val url = obj["url"]?.jsonPrimitive?.contentOrNull
                val cipher = obj["signatureCipher"]?.jsonPrimitive?.contentOrNull ?: obj["cipher"]?.jsonPrimitive?.contentOrNull
                if (url == null && cipher == null) return@mapNotNull null
                RawFormat(itag, url, cipher)
            }.associateBy { it.itag }
    return AAC_ITAGS.mapNotNull { byItag[it] }
}

/** Splits `s=…&sp=sig&url=…` (each value percent-encoded); null when there is no `url`. */
internal fun parseSignatureCipher(cipher: String): CipherParts? {
    val values =
        cipher.split('&').mapNotNull { pair ->
            val i = pair.indexOf('=')
            if (i <= 0) null else pair.substring(0, i) to pair.substring(i + 1).decodeURLQueryComponent(plusIsSpace = true)
        }.toMap()
    val url = values["url"]?.takeIf { it.isNotBlank() } ?: return null
    return CipherParts(url, values["s"], values["sp"]?.takeIf { it.isNotBlank() } ?: "signature")
}

/** The raw `n` (throttling) query value of [url], or null when it has none. */
internal fun nParameterOf(url: String): String? = queryEntries(url).firstOrNull { it.first == "n" }?.second?.decodeURLQueryComponent()

/**
 * [url] with its `n` value replaced by [newN] and, when [signature] is given, `&<signatureParam>=<signature>`
 * appended. Every other query entry is kept byte for byte.
 */
internal fun rebuildUrl(
    url: String,
    newN: String? = null,
    signature: String? = null,
    signatureParam: String = "signature",
): String {
    val q = url.indexOf('?')
    if (q < 0) return url
    val base = url.substring(0, q)
    val fragmentAt = url.indexOf('#', q).let { if (it < 0) url.length else it }
    val query = url.substring(q + 1, fragmentAt)
    val entries =
        query.split('&').filter { it.isNotEmpty() }.map { entry ->
            if (newN != null && (entry == "n" || entry.startsWith("n="))) "n=" + newN.encodeURLParameter() else entry
        }.toMutableList()
    if (signature != null) entries += "${signatureParam.encodeURLParameter()}=${signature.encodeURLParameter()}"
    return base + "?" + entries.joinToString("&")
}

/** The `clen` (content length in bytes) query value, or null. */
fun contentLengthOfUrl(url: String): Long? = queryEntries(url).firstOrNull { it.first == "clen" }?.second?.toLongOrNull()

/** The `dur` (the stream's length, written in seconds) query value in milliseconds, or null. */
fun durationMsOfUrl(url: String): Long? =
    queryEntries(url)
        .firstOrNull { it.first == "dur" }
        ?.second
        ?.toDoubleOrNull()
        ?.takeIf { it.isFinite() && it > 0 }
        ?.let { (it * 1000).roundToLong() }

private fun queryEntries(url: String): List<Pair<String, String>> {
    val q = url.indexOf('?')
    if (q < 0) return emptyList()
    val end = url.indexOf('#', q).let { if (it < 0) url.length else it }
    return url.substring(q + 1, end).split('&').mapNotNull { entry ->
        val i = entry.indexOf('=')
        if (i < 0) null else entry.substring(0, i) to entry.substring(i + 1)
    }
}

/** Error text without its URLs: a googlevideo URL carries the listener's IP, and NSError text can quote it. */
fun String?.withoutUrls(): String? = this?.replace(Regex("https?://\\S+"), "<url>")

/** What happened to a client in this session, as far as the order cares. */
internal enum class ClientEvent {
    /** It produced the URL a song plays from: first next time. */
    RESOLVED,

    /** Its URL failed the mid-file check (start-only, cut off): last for the rest of the session, still tried. */
    CUT_OFF,
}

/** [order] after [event] happened to [client]. Any other outcome (an error, a timeout) keeps the order, so it is not an event. */
internal fun <T> reorderClients(
    order: List<T>,
    client: T,
    event: ClientEvent,
): List<T> {
    if (client !in order) return order
    val rest = order.filter { it != client }
    return if (event == ClientEvent.RESOLVED) listOf(client) + rest else rest + client
}

/** True only when both URLs name an itag and itag, `clen` and `lmt` all match: the same bytes, whichever server serves them. */
fun sameFile(
    a: String,
    b: String,
): Boolean {
    fun key(url: String): List<String?> =
        listOf("itag", "clen", "lmt").map { name -> queryEntries(url).firstOrNull { it.first == name }?.second?.takeIf { it.isNotEmpty() } }
    val ka = key(a)
    val kb = key(b)
    return ka[0] != null && ka == kb
}

private val SERVER_NAME = Regex("sn-[A-Za-z0-9-]+")
private val DIGITS = Regex("[0-9]+")
private val GOOGLEVIDEO_HOST = Regex("https://([A-Za-z0-9.-]+\\.googlevideo\\.com)(?=[/?#:]|$).*", RegexOption.DOT_MATCHES_ALL)

/**
 * The same googlevideo [url] on the second server it names: `mn` is a comma list of servers and `fvip`
 * the rack number, giving `rr<fvip>---<second>.googlevideo.com`. Null when either is missing or
 * malformed, the URL is not https on googlevideo.com, or that is already the host.
 */
fun secondHost(url: String): String? {
    val match = GOOGLEVIDEO_HOST.matchEntire(url) ?: return null
    val host = match.groupValues[1]
    val entries = queryEntries(url)
    val second = entries.firstOrNull { it.first == "mn" }?.second?.split(',')?.getOrNull(1) ?: return null
    val fvip = entries.firstOrNull { it.first == "fvip" }?.second ?: return null
    if (!SERVER_NAME.matches(second) || !DIGITS.matches(fvip)) return null
    val newHost = "rr$fvip---$second.googlevideo.com"
    if (newHost == host) return null
    return "https://" + newHost + url.substring("https://".length + host.length)
}
