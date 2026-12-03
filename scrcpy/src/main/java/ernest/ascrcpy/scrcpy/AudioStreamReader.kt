package ernest.ascrcpy.scrcpy

import ernest.ascrcpy.adb.AdbChannel
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class AudioStreamReader(private val channel: AdbChannel) {
    data class Packet(val data: ByteArray, val presentationTimeUs: Long, val isConfig: Boolean)

    private val header = ByteArray(12)

    suspend fun readAacHeader(): Boolean {
        readExactly(header, 4)
        return when (val codecId = ByteBuffer.wrap(header).int) {
            0 -> false // The server could not capture audio. The video stream is still usable.
            1 -> throw IOException("scrcpy audio server configuration failed")
            CODEC_AAC -> true
            else -> throw IOException("Unsupported scrcpy audio codec: 0x${codecId.toString(16)}")
        }
    }

    suspend fun readPacket(): Packet {
        readExactly(header, header.size)
        val metadata = ByteBuffer.wrap(header)
        val ptsAndFlags = metadata.long
        val size = metadata.int
        if (ptsAndFlags < 0 || size !in 1..MAX_PACKET_SIZE) {
            throw IOException("Invalid scrcpy audio packet header")
        }
        val isConfig = ptsAndFlags and FLAG_CONFIG != 0L
        val data = ByteArray(size)
        readExactly(data, size)
        return Packet(data, if (isConfig) 0 else ptsAndFlags and PTS_MASK, isConfig)
    }

    private suspend fun readExactly(buffer: ByteArray, size: Int) {
        var offset = 0
        while (offset < size) {
            currentCoroutineContext().ensureActive()
            val count = channel.read(buffer, offset, size - offset)
            if (count < 0) throw EOFException("Unexpected end of scrcpy audio stream")
            if (count == 0) throw IOException("scrcpy audio read made no progress")
            offset += count
        }
    }

    private companion object {
        const val CODEC_AAC = 0x00616163
        const val FLAG_CONFIG = 1L shl 62
        const val PTS_MASK = (1L shl 61) - 1
        const val MAX_PACKET_SIZE = 64 * 1024
    }
}
