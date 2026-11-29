// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Span Brain

package org.ramflux.media

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import java.io.EOFException
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.ramflux.data.ImportReader

/**
 * Serves a player from `attachment.import.read` spans while the download runs (common rule 4.5, design `RangeReader`).
 * Each read asks for at most [SPAN] bytes at the player's position; a span the SDK has not downloaded yet is fetched
 * and verified first, so a seek past the verified part buffers until that segment arrives. Bytes live only in this
 * object's buffer: there is no cache data source and no file, and the buffer is wiped on close.
 *
 * Media3 calls [open] and [read] on its loading thread, which may block; the reader's suspend calls run there.
 */
@OptIn(UnstableApi::class)
class ImportDataSource(private val reader: ImportReader) : BaseDataSource(true) {
    private var uri: Uri? = null
    private var position = 0L
    private var remaining = 0L
    private var buffer = ByteArray(0)
    private var bufferAt = 0

    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        val length = reader.length
        if (dataSpec.position < 0 || dataSpec.position > length) throw IOException("stream_offset")
        position = dataSpec.position
        remaining = if (dataSpec.length == C.LENGTH_UNSET.toLong()) length - position else minOf(dataSpec.length, length - position)
        uri = dataSpec.uri
        wipe()
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(target: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        if (bufferAt >= buffer.size) {
            wipe()
            val ask = minOf(SPAN.toLong(), remaining).toInt()
            buffer = runBlocking { reader.read(position, ask) }
            bufferAt = 0
            if (buffer.isEmpty()) throw EOFException()
        }
        val count = minOf(length.toLong(), (buffer.size - bufferAt).toLong(), remaining).toInt()
        System.arraycopy(buffer, bufferAt, target, offset, count)
        bufferAt += count
        position += count
        remaining -= count
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        wipe()
        if (uri != null) {
            uri = null
            transferEnded()
        }
    }

    private fun wipe() {
        buffer.fill(0)
        buffer = ByteArray(0)
        bufferAt = 0
    }

    /** One data source per player; [reader] is the live import of the attachment being shown. */
    class Factory(private val reader: ImportReader) : DataSource.Factory {
        override fun createDataSource(): DataSource = ImportDataSource(reader)
    }

    companion object {
        /** The SDK's read limit per call (512 KiB). */
        const val SPAN = 524_288

        /** The placeholder URI the player is given; it names nothing on disk or on the network. */
        val URI: Uri = Uri.parse("ramflux-import://attachment")
    }
}
