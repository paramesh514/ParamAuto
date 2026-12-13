package com.parampilot.auto

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Bounded response reads (I-19): every HTTP body the transport
 * layer materializes in memory goes through here with a hard byte
 * cap, so a malfunctioning or hostile endpoint (a LAN address is
 * not proof of identity — see I-07/I-13) cannot OOM the app with
 * an endless or multi-gigabyte "JSON" / JPEG body. Exceeding the
 * cap throws [IOException], which lands in the callers' existing
 * failure handling exactly like a dropped connection.
 *
 * Caps are sized well above every legitimate payload: nav-status
 * snapshots with route geometry and settings pages are tens to
 * hundreds of KiB (the settings-backup document is documented at
 * 256 KiB), camera/Sentry JPEGs ~1 MiB. Streaming downloads
 * (recording video/logs) deliberately do NOT use this — they
 * write through to disk with cancellation (SgGalaxyClient
 * .downloadMedia).
 */
object BoundedIo {

    /** JSON/text responses (snapshots, settings, search, plots). */
    const val MAX_JSON_BYTES = 4 * 1024 * 1024

    /** Error bodies: only ever parsed for a short message. */
    const val MAX_ERROR_BYTES = 256 * 1024

    /** Prefix kept from a Google error body (only ~300 chars are
     *  ever journaled); see [readTextPrefix]. */
    const val MAX_ERROR_PREFIX_BYTES = 8 * 1024

    /** Raw-bytes responses (JPEG snapshots/photos, backup docs). */
    const val MAX_BYTES_BYTES = 16 * 1024 * 1024

    /** Static Galaxy WebView assets (JS/CSS/fonts/images). */
    const val MAX_ASSET_BYTES = 8 * 1024 * 1024

    /**
     * Reads [stream] fully as UTF-8 text, throwing [IOException]
     * once more than [maxBytes] bytes arrive. Closes the stream.
     */
    fun readText(stream: InputStream, maxBytes: Int = MAX_JSON_BYTES): String =
        String(readBytes(stream, maxBytes), Charsets.UTF_8)

    /**
     * Reads at most [maxBytes] from [stream] as UTF-8 text and
     * closes it, truncating instead of throwing when the body is
     * longer. For error bodies, where only a short prefix is kept
     * and an oversized proxy/HTML page must neither allocate
     * hundreds of KiB nor mask the original HTTP failure with a
     * cap exception.
     */
    fun readTextPrefix(
        stream: InputStream,
        maxBytes: Int = MAX_ERROR_PREFIX_BYTES
    ): String {
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var remaining = maxBytes
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size, remaining))
                if (n < 0) break
                out.write(buf, 0, n)
                remaining -= n
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
    }

    /**
     * Reads [stream] fully, throwing [IOException] once more than
     * [maxBytes] bytes arrive. Closes the stream. The buffer grows
     * only with bytes actually received, never pre-sized from a
     * server-supplied Content-Length.
     */
    fun readBytes(stream: InputStream, maxBytes: Int = MAX_BYTES_BYTES): ByteArray {
        stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > maxBytes) {
                    throw IOException(
                        "response exceeded $maxBytes-byte cap (I-19)"
                    )
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }
}
