package com.maxrave.data.parser

/**
 * `m:ss` with both parts zero-padded to two digits, as `"%02d:%02d".format(s / 60, s % 60)` wrote it.
 * `String.format` exists only on the JVM, so shared code pads by hand.
 */
internal fun formatMinutesSeconds(totalSeconds: Int): String =
    "${(totalSeconds / 60).toString().padStart(2, '0')}:${(totalSeconds % 60).toString().padStart(2, '0')}"
