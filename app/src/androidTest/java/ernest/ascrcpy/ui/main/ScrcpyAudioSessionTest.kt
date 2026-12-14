package ernest.ascrcpy.ui.main

import android.graphics.SurfaceTexture
import android.view.Surface
import ernest.ascrcpy.adb.AdbChannel
import ernest.ascrcpy.adb.AdbClient
import ernest.ascrcpy.adb.AdbConnectionState
import ernest.ascrcpy.adb.AdbEndpoint
import ernest.ascrcpy.scrcpy.ScrcpyClient
import ernest.ascrcpy.scrcpy.ScrcpyConfig
import ernest.ascrcpy.scrcpy.ScrcpyState
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrcpyAudioSessionTest {
    @Test fun defaultAudioOpensThreeStreamsAndKeepsTheVideoChannelWhenCaptureIsUnavailable() =
        verifySession(ScrcpyConfig())

    @Test fun disabledAudioOpensOnlyVideoAndControl() =
        verifySession(ScrcpyConfig(audioEnabled = false))

    private fun verifySession(config: ScrcpyConfig): Unit = runBlocking {
        val video = TestChannel()
        val audio = TestChannel(ByteArray(4)) // v4.0 capture-unavailable marker
        val control = TestChannel()
        val streams = if (config.audioEnabled) listOf(video, audio, control) else listOf(video, control)
        val adb = FakeAdb(streams.iterator())
        val texture = SurfaceTexture(false)
        val surface = Surface(texture)
        val client = ScrcpyClient(adb)

        try {
            withTimeout(10_000) {
                client.start(ByteArrayInputStream(ByteArray(0)), surface, config)
                assertEquals(ScrcpyState.ConnectingStreams, client.state.value)
                val options = adb.command.await().split(' ')
                assertTrue("audio=${config.audioEnabled}" in options)
                assertEquals(config.audioEnabled, "audio_codec=aac" in options)
                assertEquals(config.audioEnabled, "audio_source=output" in options)
                val scid = options.single { it.startsWith("scid=") }.substringAfter('=')
                assertEquals(List(streams.size) { "localabstract:scrcpy_$scid" }, adb.streamServices)

                if (config.audioEnabled) audio.closed.await()
                else assertFalse(audio.closed.isCompleted)
                assertFalse(video.closed.isCompleted)
                assertEquals(ScrcpyState.ConnectingStreams, client.state.value)
                client.injectKey(0, 3)
                assertEquals(14, control.writeSize)

                client.stop()
                assertEquals(ScrcpyState.Idle, client.state.value)
                streams.forEach { assertTrue(it.closed.isCompleted) }
            }
        } finally {
            client.close()
            surface.release()
            texture.release()
        }
    }

    private class TestChannel(prefix: ByteArray = ByteArray(0)) : AdbChannel {
        private val input = ByteArrayInputStream(prefix)
        val closed = CompletableDeferred<Unit>()
        var writeSize = 0
            private set

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val count = input.read(buffer, offset, length)
            if (count < 0) awaitCancellation()
            return count
        }

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            writeSize += length
        }

        override fun close() {
            closed.complete(Unit)
        }
    }

    private class FakeAdb(private val streams: Iterator<TestChannel>) : AdbClient {
        override val state = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected)
        val command = CompletableDeferred<String>()
        val streamServices = mutableListOf<String>()

        override suspend fun open(service: String): AdbChannel {
            if (service.startsWith("shell:")) {
                command.complete(service)
                return TestChannel()
            }
            streamServices += service
            return streams.next()
        }

        override suspend fun push(source: InputStream, remotePath: String, mode: Int) = Unit
        override suspend fun connect(endpoint: AdbEndpoint) = error("unused")
        override suspend fun disconnect() = Unit
        override suspend fun pull(remotePath: String, destination: OutputStream) = error("unused")
        override suspend fun shell(command: String) = error("unused")
        override fun close() = Unit
    }
}
