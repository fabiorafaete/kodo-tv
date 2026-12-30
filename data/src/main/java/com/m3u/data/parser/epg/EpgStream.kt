package com.m3u.data.parser.epg

import java.io.InputStream
import java.util.zip.GZIPInputStream

/**
 * Opens a guide whether it comes compressed or not. The content tells it: the type and the name that
 * providers give to it are often wrong.
 */
internal fun InputStream.unzippedIfNeeded(): InputStream {
    val input = buffered()
    input.mark(2)
    val isGzip = input.read() == 0x1f && input.read() == 0x8b
    input.reset()
    return if (isGzip) GZIPInputStream(input).buffered() else input
}
