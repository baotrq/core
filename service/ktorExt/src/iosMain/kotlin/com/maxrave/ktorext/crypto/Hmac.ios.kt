package com.maxrave.ktorext.crypto

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import platform.CoreCrypto.CCHmac
import platform.CoreCrypto.CCHmacAlgorithm
import platform.CoreCrypto.CC_SHA1_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA256_DIGEST_LENGTH
import platform.CoreCrypto.CC_SHA512_DIGEST_LENGTH
import platform.CoreCrypto.kCCHmacAlgSHA1
import platform.CoreCrypto.kCCHmacAlgSHA256
import platform.CoreCrypto.kCCHmacAlgSHA512
import kotlin.io.encoding.Base64
import kotlin.time.Clock

/**
 * The JVM's `Mac`, over CommonCrypto. Same output as the JVM actual: the raw MAC in standard
 * Base64 with padding (`java.util.Base64.getEncoder()`).
 */
@OptIn(ExperimentalForeignApi::class)
actual class Hmac actual constructor(
    algorithm: String,
    secretKey: String,
) {
    private val tokenTtl: Long = 300_000 // 5 minutes in milliseconds
    private val key = secretKey.encodeToByteArray()
    private val alg: CCHmacAlgorithm
    private val digestLength: Int

    init {
        when (algorithm.uppercase()) {
            "HMACSHA1" -> {
                alg = kCCHmacAlgSHA1
                digestLength = CC_SHA1_DIGEST_LENGTH
            }

            "HMACSHA256" -> {
                alg = kCCHmacAlgSHA256
                digestLength = CC_SHA256_DIGEST_LENGTH
            }

            "HMACSHA512" -> {
                alg = kCCHmacAlgSHA512
                digestLength = CC_SHA512_DIGEST_LENGTH
            }

            else -> throw IllegalArgumentException("Unsupported HMAC algorithm: $algorithm")
        }
    }

    actual fun getMacTimestampPair(uri: String): Pair<String, String> {
        val timestamp = Clock.System.now().toEpochMilliseconds().toString()
        return generateHmac("$timestamp$uri") to timestamp
    }

    actual fun generateHmac(data: String): String {
        val input = data.encodeToByteArray()
        val out = ByteArray(digestLength)
        // usePinned on an empty array has no address to give, so pin a one-byte stand-in instead;
        // CCHmac reads nothing from it when the length is 0.
        val keyBytes = if (key.isEmpty()) ByteArray(1) else key
        val inputBytes = if (input.isEmpty()) ByteArray(1) else input
        keyBytes.usePinned { k ->
            inputBytes.usePinned { d ->
                out.usePinned { o ->
                    CCHmac(alg, k.addressOf(0), key.size.convert(), d.addressOf(0), input.size.convert(), o.addressOf(0))
                }
            }
        }
        return Base64.Default.encode(out)
    }

    actual fun validateHmac(
        data: String,
        hmac: String,
    ): Boolean = generateHmac(data) == hmac

    actual fun isValidTimestamp(timestamp: String): Boolean {
        val requestTime = timestamp.toLongOrNull() ?: return false
        return (Clock.System.now().toEpochMilliseconds() - requestTime) < tokenTtl
    }
}
