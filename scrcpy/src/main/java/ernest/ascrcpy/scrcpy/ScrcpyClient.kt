package ernest.ascrcpy.scrcpy

import android.util.Log
import android.view.Surface
import ernest.ascrcpy.adb.AdbChannel
import ernest.ascrcpy.adb.AdbClient
import java.io.Closeable
import java.io.InputStream
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

class ScrcpyClient(private val adb: AdbClient) : Closeable {
    private val mutableState = MutableStateFlow<ScrcpyState>(ScrcpyState.Idle)
    val state: StateFlow<ScrcpyState> = mutableState.asStateFlow()

    private val mutableDisplayPower = MutableStateFlow(true)
    /** Last requested display power; the server does not acknowledge physical display state. */
    val displayPower: StateFlow<Boolean> = mutableDisplayPower.asStateFlow()
    private val displayPowerMutex = kotlinx.coroutines.sync.Mutex()

    private var scope: CoroutineScope? = null
    private var videoChannel: AdbChannel? = null
    private var audioChannel: AdbChannel? = null
    private var controlChannel: AdbChannel? = null
    private var videoJob: Job? = null
    private var audioJob: Job? = null
    private var serverJob: Job? = null
    @Volatile private var serverChannel: AdbChannel? = null
    private var controller: ControlMessageWriter? = null
    @Volatile private var sessionGeneration = 0L

    suspend fun start(server: InputStream, surface: Surface, config: ScrcpyConfig = ScrcpyConfig()) {
        stop()
        val generation = ++sessionGeneration
        try {
            mutableState.value = ScrcpyState.InstallingServer
            adb.push(server, SERVER_PATH, 0x1A4)
            val scid = Random.nextInt(1, Int.MAX_VALUE)
            mutableState.value = ScrcpyState.StartingServer
            val command = buildString {
                append("CLASSPATH=$SERVER_PATH app_process / com.genymobile.scrcpy.Server $SERVER_VERSION ")
                append("scid=${scid.toString(16).padStart(8, '0')} tunnel_forward=true ")
                append("audio=${config.audioEnabled} ")
                if (config.audioEnabled) append("audio_codec=aac audio_source=output ")
                append("video_codec=h264 max_size=${config.maxSize} ")
                append("video_bit_rate=${config.videoBitRate} max_fps=${config.maxFps} ")
                append("send_device_meta=false send_dummy_byte=false cleanup=false")
            }
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            serverJob = scope!!.launch {
                var channel: AdbChannel? = null
                try {
                    // A long-lived shell() holds the facade's operation mutex, preventing
                    // diagnostics and device-management shell commands during mirroring.
                    // Own a raw public channel instead, and drain output without logging it.
                    channel = adb.open("shell:$command")
                    if (generation != sessionGeneration) return@launch
                    serverChannel = channel
                    drainServerOutput(channel)
                    if (generation == sessionGeneration && currentCoroutineContext().isActive) {
                        mutableState.value = ScrcpyState.Failed(IllegalStateException("scrcpy server exited"))
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (generation == sessionGeneration) mutableState.value = ScrcpyState.Failed(error)
                } finally {
                    channel?.close()
                    if (serverChannel === channel) serverChannel = null
                }
            }
            mutableState.value = ScrcpyState.ConnectingStreams
            val socketName = "scrcpy_${scid.toString(16).padStart(8, '0')}"
            videoChannel = openWithRetry("localabstract:$socketName")
            if (config.audioEnabled) audioChannel = openWithRetry("localabstract:$socketName")
            controlChannel = openWithRetry("localabstract:$socketName")
            controller = ControlMessageWriter(checkNotNull(controlChannel))
            videoJob = scope!!.launch {
                runCatching {
                    VideoStreamDecoder(checkNotNull(videoChannel), surface) { videoSize ->
                        if (generation == sessionGeneration) {
                            mutableState.value = ScrcpyState.Streaming(videoSize)
                        }
                    }.run()
                }.onFailure {
                    if (generation == sessionGeneration && it !is kotlinx.coroutines.CancellationException) {
                        mutableState.value = ScrcpyState.Failed(it)
                    }
                }
            }
            audioChannel?.let { channel ->
                audioJob = scope!!.launch {
                    try {
                        AudioStreamDecoder(channel).run()
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        if (generation == sessionGeneration && currentCoroutineContext().isActive) {
                            Log.w("ScrcpyAudio", "Audio forwarding stopped (${error.javaClass.simpleName})")
                        }
                    } finally {
                        channel.close()
                    }
                }
            }
        } catch (error: Throwable) {
            if (generation == sessionGeneration) {
                stopChannels()
                if (error !is CancellationException) {
                    mutableState.value = ScrcpyState.Failed(error)
                }
            }
            throw error
        }
    }

    suspend fun injectTouch(action: Int, pointerId: Long, x: Int, y: Int, pressure: Float) {
        val videoSize = (state.value as? ScrcpyState.Streaming)?.videoSize ?: return
        controller?.injectTouch(action, pointerId, x, y, videoSize, pressure)
    }

    suspend fun injectKey(action: Int, keyCode: Int) {
        controller?.injectKey(action, keyCode)
    }

    suspend fun toggleDisplayPower() {
        displayPowerMutex.lock()
        try {
            if (state.value !is ScrcpyState.Streaming) return
            val writer = controller ?: return
            val generation = sessionGeneration
            val on = !mutableDisplayPower.value
            writer.setDisplayPower(on)
            if (generation == sessionGeneration) mutableDisplayPower.value = on
        } finally {
            displayPowerMutex.unlock()
        }
    }

    fun stop() {
        sessionGeneration++
        stopChannels()
        mutableState.value = ScrcpyState.Idle
    }

    private fun stopChannels() {
        videoJob?.cancel()
        videoJob = null
        audioJob?.cancel()
        audioJob = null
        serverJob?.cancel()
        serverJob = null
        serverChannel?.close()
        serverChannel = null
        scope?.cancel()
        scope = null
        videoChannel?.close()
        videoChannel = null
        audioChannel?.close()
        audioChannel = null
        controlChannel?.close()
        controlChannel = null
        controller = null
        mutableDisplayPower.value = true
    }

    private suspend fun openWithRetry(service: String): AdbChannel {
        var lastError: Throwable? = null
        repeat(40) {
            try {
                return adb.open(service)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                lastError = error
                delay(100)
            }
        }
        throw IllegalStateException("Timed out opening $service", lastError)
    }

    override fun close() = stop()

    private companion object {
        const val SERVER_VERSION = "4.0"
        const val SERVER_PATH = "/data/local/tmp/ascrcpy-server.jar"
    }
}
