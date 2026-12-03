package ernest.ascrcpy.scrcpy

import ernest.ascrcpy.adb.AdbChannel
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.io.IOException
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioStreamReaderTest {
    @Test fun readsFragmentedAacConfigAndFrameWithFlaggedPts(): Unit = runBlocking {
        val config = byteArrayOf(0x11, 0x90.toByte())
        val frame = byteArrayOf(0x21, 0x10, 0x04, 0x60)
        val bytes = ByteBuffer.allocate(4 + 12 + config.size + 12 + frame.size)
            .putInt(0x00616163)
            .putLong(1L shl 62).putInt(config.size).put(config)
            .putLong((1L shl 61) or 123_456L).putInt(frame.size).put(frame)
            .array()
        val reader = reader(bytes)

        assertTrue(reader.readAacHeader())
        val configPacket = reader.readPacket()
        assertTrue(configPacket.isConfig)
        assertEquals(0L, configPacket.presentationTimeUs)
        assertArrayEquals(config, configPacket.data)
        val mediaPacket = reader.readPacket()
        assertFalse(mediaPacket.isConfig)
        assertEquals(123_456L, mediaPacket.presentationTimeUs)
        assertArrayEquals(frame, mediaPacket.data)
    }

    @Test fun handlesDisabledAudioAndRejectsUnsupportedCodecIds() {
        assertFalse(runBlocking { reader(ByteArray(4)).readAacHeader() })
        for (codecId in listOf(1, 0x6f707573)) {
            assertThrows(IOException::class.java) {
                runBlocking { reader(ByteBuffer.allocate(4).putInt(codecId).array()).readAacHeader() }
            }
        }
    }

    @Test fun rejectsInvalidLengthsBeforeReadingThePayload() {
        for (size in listOf(0, -1, 64 * 1024 + 1)) {
            val header = ByteBuffer.allocate(12).putLong(100L).putInt(size).array()
            val error = assertThrows(IOException::class.java) {
                runBlocking { reader(header).readPacket() }
            }
            assertEquals("Invalid scrcpy audio packet header", error.message)
        }
    }

    @Test fun rejectsTruncatedAudioPayload() {
        val bytes = ByteBuffer.allocate(13).putLong(100L).putInt(2).put(0x21).array()
        assertThrows(EOFException::class.java) {
            runBlocking { reader(bytes).readPacket() }
        }
    }

    @Test fun rejectsTruncatedCodecAndFrameHeaders() {
        assertThrows(EOFException::class.java) {
            runBlocking { reader(ByteArray(3)).readAacHeader() }
        }
        assertThrows(EOFException::class.java) {
            runBlocking { reader(ByteArray(11)).readPacket() }
        }
    }

    private fun reader(bytes: ByteArray): AudioStreamReader {
        val input = ByteArrayInputStream(bytes)
        val channel = object : AdbChannel {
            override suspend fun read(buffer: ByteArray, offset: Int, length: Int) =
                input.read(buffer, offset, minOf(length, 2))

            override suspend fun write(buffer: ByteArray, offset: Int, length: Int) =
                error("Audio stream is read-only")

            override fun close() = Unit
        }
        return AudioStreamReader(channel)
    }
}
