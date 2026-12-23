package com.patria.app

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** Plays "tg:partSize:total|url1|url2..." as one file, fetching only the piece being watched. */
private class ChunkDataSource : BaseDataSource(true) {
    private var spec: DataSpec? = null
    private var urls = emptyList<String>()
    private var part = 1L
    private var total = 0L
    private var position = 0L
    private var remaining = 0L
    private var connection: HttpURLConnection? = null
    private var stream: InputStream? = null

    override fun open(dataSpec: DataSpec): Long {
        val pieces = dataSpec.uri.toString().removePrefix("tg:").split("|")
        val (p, t) = pieces[0].split(":").map { it.toLong() }
        part = p; total = t; urls = pieces.drop(1)
        position = dataSpec.position
        remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) dataSpec.length else total - position
        if (remaining < 0) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
        spec = dataSpec
        transferInitializing(dataSpec)
        transferStarted(dataSpec)
        return remaining
    }

    private fun openPart(): InputStream {
        val offset = position % part
        val c = URL(urls[(position / part).toInt()]).openConnection() as HttpURLConnection
        c.connectTimeout = 20_000
        c.readTimeout = 30_000
        if (offset > 0) c.setRequestProperty("Range", "bytes=$offset-")
        val code = c.responseCode
        if (code != 200 && code != 206) { c.disconnect(); throw IOException("File server returned $code") }
        val input = c.inputStream
        if (code == 200) { // server ignored the range: skip to the right place
            var left = offset
            val scratch = ByteArray(16 * 1024)
            while (left > 0) {
                val n = input.read(scratch, 0, minOf(left, scratch.size.toLong()).toInt())
                if (n < 0) throw IOException("Piece is shorter than expected")
                left -= n
            }
        }
        connection = c
        stream = input
        return input
    }

    private fun closePart() {
        runCatching { stream?.close() }
        connection?.disconnect()
        stream = null
        connection = null
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val input = stream ?: openPart()
        val leftInPart = minOf(part - position % part, total - position)
        val count = input.read(buffer, offset, minOf(length.toLong(), remaining, leftInPart).toInt())
        if (count < 0) throw IOException("Piece ended early")
        position += count
        remaining -= count
        if (position % part == 0L) closePart()
        bytesTransferred(count)
        return count
    }

    override fun getUri(): Uri? = spec?.uri

    override fun close() {
        closePart()
        if (spec != null) { spec = null; transferEnded() }
    }
}

private class PatriaDataSource(private val normal: DataSource) : DataSource {
    private var active: DataSource = normal
    private val listeners = mutableListOf<TransferListener>()
    override fun addTransferListener(transferListener: TransferListener) {
        listeners += transferListener
        normal.addTransferListener(transferListener)
    }
    override fun open(dataSpec: DataSpec): Long {
        active = if (dataSpec.uri.scheme == "tg") ChunkDataSource().also { c -> listeners.forEach { c.addTransferListener(it) } } else normal
        return active.open(dataSpec)
    }
    override fun read(buffer: ByteArray, offset: Int, length: Int) = active.read(buffer, offset, length)
    override fun getUri() = active.uri
    override fun getResponseHeaders() = active.responseHeaders
    override fun close() = active.close()
}

fun newPlayer(context: Context): ExoPlayer {
    val normal = DefaultDataSource.Factory(context)
    val factory = DataSource.Factory { PatriaDataSource(normal.createDataSource()) }
    return ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(context).setDataSourceFactory(factory)).build()
}
