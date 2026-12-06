package com.app.market.data.download

private val satisfiedRange = Regex("""bytes (\d+)-(\d+)/(\d+|\*)""", RegexOption.IGNORE_CASE)

/** End offset (exclusive) for a complete response to an open-ended range request. */
internal fun partialDownloadEnd(contentRange: String?, offset: Long, expectedSize: Long): Long? {
    val match = contentRange?.trim()?.let(satisfiedRange::matchEntire) ?: return null
    val (startText, endText, totalText) = match.destructured
    val start = startText.toLongOrNull() ?: return null
    val end = endText.toLongOrNull() ?: return null
    val total = if (totalText == "*") null else totalText.toLongOrNull() ?: return null
    if (start != offset || end < start || end == Long.MAX_VALUE) return null
    val endExclusive = end + 1
    if (total != null && endExclusive != total) return null
    if (expectedSize > 0L && endExclusive != expectedSize) return null
    return endExclusive
}

internal fun completeUnsatisfiedRange(contentRange: String?, offset: Long): Boolean =
    contentRange?.trim()?.equals("bytes */$offset", ignoreCase = true) == true
